package dev.anneal.client.mixin;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.anneal.client.metal.CompilationMetrics;
import dev.anneal.client.metal.PipelinePrewarm;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.concurrent.CompletableFuture;

@Mixin(PipelineCache.class)
public class PipelineCacheMixin {
    /** Only cache misses reach the join, so cache hits cost nothing here. */
    @WrapOperation(method="get",at=@At(value="INVOKE",target="Ljava/util/concurrent/CompletableFuture;join()Ljava/lang/Object;"))
    private Object anneal$observeRequiredWait(CompletableFuture<?> future,Operation<Object> original,@Local(argsOnly=true) RenderPipeline pipeline){
        // A post chain that prewarm_pipelines loads on purpose waits for its compile; that is not a miss.
        if(PipelinePrewarm.stepping())return original.call(future);
        boolean pending=!future.isDone();long start=System.nanoTime();
        try{return original.call(future);}finally{
            long waited=System.nanoTime()-start;
            CompilationMetrics.waited(waited,pending);
            if(dev.anneal.BuildProfile.DEVELOPMENT&&pending)dev.anneal.client.play.PlayRecorder.pipelineMiss(pipeline==null?"?":String.valueOf(pipeline.getLocation()),waited);
        }
    }

    /** The reload's cache fill: counts the pipelines prewarm_pipelines handed to it. */
    @Inject(method="insert",at=@At("HEAD"))
    private void anneal$inserted(RenderPipeline pipeline,CompiledRenderPipeline compiled,CallbackInfo ci){PipelinePrewarm.inserted(pipeline);}
}
