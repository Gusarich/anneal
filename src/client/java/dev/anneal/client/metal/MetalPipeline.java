package dev.anneal.client.metal;

import com.google.gson.*;
import com.mojang.renderpearl.api.pipeline.*;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;
import static org.lwjgl.util.spvc.Spvc.*;
import java.nio.ByteOrder;
import java.util.Arrays;

final class MetalPipeline implements BackendRenderPipeline {
    long handle;
    final CompiledRenderPipeline.CreateInfo info;
    final CompiledRenderPipeline.CreateInfo.Uniform[] uniformByBinding;
    final int[] mslSlot;
    final int[] mslSamplerSlot;
    static volatile MetalPipeline solidTerrain;
    final TerrainShaderLayer terrainLayer;
    private final JsonObject description;

    MetalPipeline(CompiledRenderPipeline.CreateInfo info) {
        this.info=info;
        int maxBinding=-1;
        for(var u:info.uniforms())if(u.binding()>maxBinding)maxBinding=u.binding();
        int tableSize=maxBinding+1;
        this.uniformByBinding=new CompiledRenderPipeline.CreateInfo.Uniform[tableSize];
        this.mslSlot=new int[tableSize];
        this.mslSamplerSlot=new int[tableSize];
        Arrays.fill(this.mslSlot,-1);
        Arrays.fill(this.mslSamplerSlot,-1);
        int nextBuf=0,nextTex=0,nextSamp=0;
        JsonObject uniformSlots=new JsonObject();
        JsonObject samplerSlots=new JsonObject();
        for(var u:info.uniforms()){
            int b=u.binding();
            if(b<0)throw new IllegalStateException("Negative uniform binding: "+b);
            uniformByBinding[b]=u;
            switch(u.type()){
                case UNIFORM_BUFFER->{
                    if(nextBuf>=16)throw new IllegalStateException("Uniform buffer count collides with vertex buffers: "+nextBuf);
                    mslSlot[b]=nextBuf++;
                }
                case COMBINED_IMAGE_SAMPLER->{
                    if(nextTex>=31)throw new IllegalStateException("Texture binding count exceeds Metal table: "+nextTex);
                    if(nextSamp>=16)throw new IllegalStateException("Sampler binding count exceeds Metal table: "+nextSamp);
                    mslSlot[b]=nextTex++;
                    mslSamplerSlot[b]=nextSamp++;
                    samplerSlots.addProperty(u.name(),mslSamplerSlot[b]);
                }
                case TEXEL_BUFFER,INPUT_ATTACHMENT->{
                    if(nextTex>=31)throw new IllegalStateException("Texture binding count exceeds Metal table: "+nextTex);
                    mslSlot[b]=nextTex++;
                }
            }
            uniformSlots.addProperty(u.name(),mslSlot[b]);
        }

        JsonObject root=new JsonObject();
        root.addProperty("name",info.name());
        root.add("uniform_slots",uniformSlots);
        root.add("sampler_slots",samplerSlots);
        JsonArray shaders=new JsonArray();
        long translationStart=System.nanoTime();
        for(var shader:info.shaders()) {
            shaders.add(translate(shader,info,mslSlot,mslSamplerSlot));
        }
        CompilationMetrics.translated(System.nanoTime()-translationStart);
        root.add("shaders",shaders);

        JsonArray buffers=new JsonArray();
        for(var b:info.vertexBuffers()){JsonObject o=new JsonObject();o.addProperty("slot",b.bufferSlot()+16);o.addProperty("stride",b.stride());o.addProperty("step",b.stepRate());buffers.add(o);}
        root.add("buffers",buffers);
        JsonArray attrs=new JsonArray();
        for(var a:info.attribBindings()){JsonObject o=new JsonObject();o.addProperty("slot",a.bufferSlot()+16);o.addProperty("location",a.location());o.addProperty("offset",a.offset());o.addProperty("format",a.format().ordinal());attrs.add(o);}
        root.add("attributes",attrs);

        var subpass=info.subpass();
        var layoutFormats=subpass.renderPassLayout().attachmentFormats();
        var subpassColors=subpass.colorAttachments();
        JsonArray targets=new JsonArray();
        for(int i=0;i<subpassColors.size();i++) {
            int attIdx=subpassColors.getByte(i);
            if(attIdx==RenderPassLayout.ATTACHMENT_UNUSED){targets.add(JsonNull.INSTANCE);continue;}
            var c=i<info.colorTargetStates().size()?info.colorTargetStates().get(i):null;
            JsonObject o=new JsonObject();
            o.addProperty("format",layoutFormats.get(attIdx).ordinal());
            o.addProperty("mask",c==null?0:c.writeMask());
            if(c!=null&&c.blendFunction().isPresent()) {
                var blend=c.blendFunction().get();JsonArray factors=new JsonArray();
                factors.add(blend.color().sourceFactor().ordinal());factors.add(blend.color().destFactor().ordinal());factors.add(blend.color().op().ordinal());
                factors.add(blend.alpha().sourceFactor().ordinal());factors.add(blend.alpha().destFactor().ordinal());factors.add(blend.alpha().op().ordinal());
                o.add("blend",factors);
            }
            targets.add(o);
        }
        root.add("targets",targets);
        root.addProperty("cull",info.cull());
        root.addProperty("wireframe",info.polygonMode()==PolygonMode.WIREFRAME);
        root.addProperty("topology",info.primitiveTopology().ordinal());

        int dsIdx=subpass.depthStencilAttachment();
        if(dsIdx!=RenderPassLayout.ATTACHMENT_UNUSED){
            var dsFmt=layoutFormats.get(dsIdx);
            root.addProperty("depthFormat",dsFmt.hasDepthAspect()?dsFmt.ordinal():-1);
            root.addProperty("stencilFormat",dsFmt.hasStencilAspect()?dsFmt.ordinal():-1);
        }else{
            root.addProperty("depthFormat",-1);
            root.addProperty("stencilFormat",-1);
        }

        var depth=info.depthStencilState();
        root.addProperty("depth",depth!=null);
        if(depth!=null){
            root.addProperty("compare",depth.depthTest().ordinal());
            root.addProperty("writeDepth",depth.writeDepth());
            root.addProperty("bias",depth.depthBiasConstant());
            root.addProperty("slope",depth.depthBiasScaleFactor());
            var stencil=depth.stencilTest();
            if(stencil!=null){
                JsonObject st=new JsonObject();
                st.add("front",stencilFace(stencil.front()));
                st.add("back",stencilFace(stencil.back()));
                root.add("stencil",st);
            }
        }
        root.addProperty("arithmetic_policy","safe-precise-no-contract-v1");
        terrainLayer=TerrainShaderLayer.SOLID.matches(info.name())?TerrainShaderLayer.SOLID:null;
        description=terrainLayer==null?null:root;
        String json=root.toString();
        if(dev.anneal.BuildProfile.DEVELOPMENT)ShaderDiagnostics.enqueue(json);
        long compileStart=System.nanoTime();
        try{handle=MetalNative.pipeline(json);}finally{CompilationMetrics.nativeCompile(System.nanoTime()-compileStart);}
        if(terrainLayer==TerrainShaderLayer.SOLID){
            solidTerrain=this;
            if(dev.anneal.BuildProfile.DEVELOPMENT)OcclusionCulling.prewarm(this);
        }
    }

    private static JsonObject stencilFace(StencilTest.PerFace face) {
        JsonObject o=new JsonObject();
        o.addProperty("fail",face.fail().ordinal());
        o.addProperty("pass",face.pass().ordinal());
        o.addProperty("depthFail",face.depthFail().ordinal());
        o.addProperty("compare",face.compare().ordinal());
        o.addProperty("compareMask",face.compareMask()&0xFF);
        o.addProperty("writeMask",face.writeMask()&0xFF);
        o.addProperty("reference",face.reference()&0xFF);
        return o;
    }

    private static JsonObject translate(SpvModule shader,CompiledRenderPipeline.CreateInfo info,int[] mslSlot,int[] mslSamplerSlot) {
        try(var stack=MemoryStack.stackPush()) {
            var out=stack.mallocPointer(1);check(spvc_context_create(out),0);long context=out.get(0);
            try {
                var words=shader.spv().duplicate().order(ByteOrder.nativeOrder()).asIntBuffer();
                check(spvc_context_parse_spirv(context,words,words.remaining(),out),context);long ir=out.get(0);
                check(spvc_context_create_compiler(context,SPVC_BACKEND_MSL,ir,SPVC_CAPTURE_MODE_TAKE_OWNERSHIP,out),context);long compiler=out.get(0);
                check(spvc_compiler_create_compiler_options(compiler,out),context);long options=out.get(0);
                check(spvc_compiler_options_set_uint(options,SPVC_COMPILER_OPTION_MSL_VERSION,30100),context);
                check(spvc_compiler_options_set_bool(options,SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE,true),context);
                // RenderPearl framebuffer storage is bottom-origin (including screenshots and sampled
                // lightmaps). Metal's viewport is top-origin, so preserve the game's storage convention.
                check(spvc_compiler_options_set_bool(options,SPVC_COMPILER_OPTION_FLIP_VERTEX_Y,true),context);
                check(spvc_compiler_install_compiler_options(compiler,options),context);
                int stage=shader.type()==ShaderType.VERTEX?0:4;
                for(var u:info.uniforms()) {
                    int b=u.binding();
                    var binding=SpvcMslResourceBinding.calloc(stack);spvc_msl_resource_binding_init(binding);
                    binding.stage(stage).desc_set(0).binding(b);
                    switch(u.type()){
                        case UNIFORM_BUFFER->binding.msl_buffer(mslSlot[b]);
                        case COMBINED_IMAGE_SAMPLER->binding.msl_texture(mslSlot[b]).msl_sampler(mslSamplerSlot[b]);
                        case TEXEL_BUFFER,INPUT_ATTACHMENT->binding.msl_texture(mslSlot[b]);
                    }
                    check(spvc_compiler_msl_add_resource_binding(compiler,binding),context);
                }
                var push=SpvcMslResourceBinding.calloc(stack);spvc_msl_resource_binding_init(push);
                push.stage(stage).desc_set(SPVC_MSL_PUSH_CONSTANT_DESC_SET).binding(SPVC_MSL_PUSH_CONSTANT_BINDING).msl_buffer(30);
                check(spvc_compiler_msl_add_resource_binding(compiler,push),context);
                check(spvc_compiler_compile(compiler,out),context);
                JsonObject result=new JsonObject();result.addProperty("stage",stage);result.addProperty("source",MemoryUtil.memUTF8(out.get(0)));
                result.addProperty("entry",spvc_compiler_get_cleansed_entry_point_name(compiler,shader.entryPoint(),stage));
                if(MetalMetrics.gpuIndexedIcb&&info.name().contains("terrain")&&(info.name().endsWith("_multi_draw")||info.name().endsWith("_multidraw"))){
                    var converted=IndirectShaderResources.translate(result.get("source").getAsString(),result.get("entry").getAsString());
                    result.addProperty("source",converted.source());
                    result.addProperty("icb_texture_mask",converted.textureMask());
                    result.addProperty("icb_sampler_mask",converted.samplerMask());
                }
                return result;
            } finally {spvc_context_destroy(context);}
        }
    }
    static void check(int status,long context){if(status!=SPVC_SUCCESS)throw new IllegalStateException("SPIRV-Cross "+status+": "+(context==0?"context creation":spvc_context_get_last_error_string(context)));}
    static MetalPipeline solidTerrain(){var value=solidTerrain;return value==null||value.isClosed()?null:value;}
    JsonObject occluderDescription(){if(terrainLayer!=TerrainShaderLayer.SOLID)throw new IllegalStateException("occluder depth requires the SOLID terrain pipeline");return OcclusionShader.generate(description);}
    public boolean isClosed(){return handle==0;}public void close(){if(handle!=0){if(solidTerrain==this)solidTerrain=null;MetalNative.call(MetalNative.RELEASE,handle);handle=0;}}
}
