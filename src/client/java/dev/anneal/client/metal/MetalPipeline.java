package dev.anneal.client.metal;

import com.google.gson.*;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.api.pipeline.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;
import static org.lwjgl.util.spvc.Spvc.*;
import java.nio.ByteOrder;
import java.nio.file.Files;

final class MetalPipeline implements BackendRenderPipeline {
    long handle; final CreateInfo info;
    static volatile MetalPipeline solidTerrain;
    final TerrainShaderLayer terrainLayer;
    private final JsonObject description;
    MetalPipeline(CreateInfo info) {
        this.info=info;
        JsonObject root=new JsonObject();root.addProperty("name",info.name());
        JsonArray shaders=new JsonArray();
        long translationStart=System.nanoTime();
        for(var shader:info.shaders()) {
            var translated=translate(shader,info);shaders.add(translated);
        }
        CompilationMetrics.translated(System.nanoTime()-translationStart);
        root.add("shaders",shaders);
        JsonArray buffers=new JsonArray();
        for(var b:info.vertexBuffers()){JsonObject o=new JsonObject();o.addProperty("slot",b.bufferSlot()+16);o.addProperty("stride",b.stride());o.addProperty("step",b.stepRate());buffers.add(o);}
        root.add("buffers",buffers);
        JsonArray attrs=new JsonArray();
        for(var a:info.attribBindings()){JsonObject o=new JsonObject();o.addProperty("slot",a.bufferSlot()+16);o.addProperty("location",a.location());o.addProperty("offset",a.offset());o.addProperty("format",a.format().ordinal());attrs.add(o);}
        root.add("attributes",attrs);
        JsonArray targets=new JsonArray();
        for(var c:info.colorTargetStates()) {
            if(c==null){targets.add(JsonNull.INSTANCE);continue;}
            JsonObject o=new JsonObject();o.addProperty("format",c.format().ordinal());o.addProperty("mask",c.writeMask());
            if(c.blendFunction().isPresent()) {
                var blend=c.blendFunction().get();JsonArray factors=new JsonArray();
                factors.add(blend.color().sourceFactor().ordinal());factors.add(blend.color().destFactor().ordinal());factors.add(blend.color().op().ordinal());
                factors.add(blend.alpha().sourceFactor().ordinal());factors.add(blend.alpha().destFactor().ordinal());factors.add(blend.alpha().op().ordinal());o.add("blend",factors);
            } targets.add(o);
        }
        root.add("targets",targets);root.addProperty("cull",info.cull());root.addProperty("wireframe",info.polygonMode()==PolygonMode.WIREFRAME);
        root.addProperty("topology",info.primitiveTopology().ordinal());
        var depth=info.depthStencilState();root.addProperty("depth",depth!=null);
        if(depth!=null){root.addProperty("compare",depth.depthTest().ordinal());root.addProperty("writeDepth",depth.writeDepth());root.addProperty("bias",depth.depthBiasConstant());root.addProperty("slope",depth.depthBiasScaleFactor());}
        root.addProperty("arithmetic_policy","safe-precise-no-contract-v1");
        terrainLayer=info.name().equals(TerrainShaderLayer.SOLID.sourcePipeline())?TerrainShaderLayer.SOLID:null;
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
    private static JsonObject translate(CreateInfo.Shader shader,CreateInfo info) {
        try(var stack=MemoryStack.stackPush()) {
            var out=stack.mallocPointer(1);check(spvc_context_create(out),0);long context=out.get(0);
            try {
                var words=shader.module().spv().duplicate().order(ByteOrder.nativeOrder()).asIntBuffer();
                check(spvc_context_parse_spirv(context,words,words.remaining(),out),context);long ir=out.get(0);
                check(spvc_context_create_compiler(context,SPVC_BACKEND_MSL,ir,SPVC_CAPTURE_MODE_TAKE_OWNERSHIP,out),context);long compiler=out.get(0);
                check(spvc_compiler_create_compiler_options(compiler,out),context);long options=out.get(0);
                check(spvc_compiler_options_set_uint(options,SPVC_COMPILER_OPTION_MSL_VERSION,30100),context);
                check(spvc_compiler_options_set_bool(options,SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE,true),context);
                // RenderPearl framebuffer storage is bottom-origin (including screenshots and sampled
                // lightmaps). Metal's viewport is top-origin, so preserve the game's storage convention.
                check(spvc_compiler_options_set_bool(options,SPVC_COMPILER_OPTION_FLIP_VERTEX_Y,true),context);
                check(spvc_compiler_install_compiler_options(compiler,options),context);
                int stage=shader.module().type()==ShaderType.VERTEX?0:4;
                for(int i=0;i<info.uniforms().size();i++) {
                    if(i>=16)throw new IllegalStateException("Uniform index collides with reserved vertex buffers: "+i);
                    var binding=SpvcMslResourceBinding.calloc(stack);spvc_msl_resource_binding_init(binding);
                    binding.stage(stage).desc_set(0).binding(i).msl_buffer(i).msl_texture(i).msl_sampler(i);
                    check(spvc_compiler_msl_add_resource_binding(compiler,binding),context);
                }
                var push=SpvcMslResourceBinding.calloc(stack);spvc_msl_resource_binding_init(push);
                push.stage(stage).desc_set(SPVC_MSL_PUSH_CONSTANT_DESC_SET).binding(SPVC_MSL_PUSH_CONSTANT_BINDING).msl_buffer(30);
                check(spvc_compiler_msl_add_resource_binding(compiler,push),context);
                check(spvc_compiler_compile(compiler,out),context);
                JsonObject result=new JsonObject();result.addProperty("stage",stage);result.addProperty("source",MemoryUtil.memUTF8(out.get(0)));
                result.addProperty("entry",spvc_compiler_get_cleansed_entry_point_name(compiler,shader.entryPoint(),stage));
                if(MetalMetrics.gpuIndexedIcb&&info.name().contains("terrain")&&info.name().endsWith("_multidraw")){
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
