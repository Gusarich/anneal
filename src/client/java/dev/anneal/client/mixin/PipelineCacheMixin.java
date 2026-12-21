package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.PipelineBuilder;
import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import dev.anneal.client.metal.CompilationMetrics;
import dev.anneal.client.metal.PipelinePrewarm;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PipelineCache.class)
public class PipelineCacheMixin {
    /** Only cache misses reach compilePipeline, so cache hits cost nothing here. */
    @WrapOperation(method="get(Lcom/mojang/blaze3d/pipeline/PipelineCache$Key;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;",
        at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/pipeline/PipelineBuilder;compilePipeline(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout$Subpass;Lcom/mojang/blaze3d/pipeline/ShaderSource;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline$Pending;"))
    private CompiledRenderPipeline.Pending anneal$observeMissCompile(PipelineBuilder builder,RenderPipeline pipeline,
            RenderPassLayout.Subpass subpass,ShaderSource source,Operation<CompiledRenderPipeline.Pending> original){
        // A post chain that prewarm_pipelines loads on purpose compiles on demand; that is not a miss.
        if(PipelinePrewarm.stepping())return original.call(builder,pipeline,subpass,source);
        long start=System.nanoTime();
        try{return original.call(builder,pipeline,subpass,source);}finally{
            long waited=System.nanoTime()-start;
            CompilationMetrics.waited(waited,true);
            if(dev.anneal.BuildProfile.DEVELOPMENT)dev.anneal.client.play.PlayRecorder.pipelineMiss(pipeline==null?"?":String.valueOf(pipeline.getLocation()),waited);
        }
    }

    /** The reload's cache fill: counts any pipelines prewarm_pipelines handed to it. */
    @Inject(method="insert",at=@At("HEAD"))
    private void anneal$inserted(PipelineCache.Key key,CompiledRenderPipeline compiled,CallbackInfo ci){
        if(key!=null)PipelinePrewarm.inserted(key.pipeline());
    }
}
