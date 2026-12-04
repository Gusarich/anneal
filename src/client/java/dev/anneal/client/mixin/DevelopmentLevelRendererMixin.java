package dev.anneal.client.mixin;
import dev.anneal.client.bench.StageProfiler;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
@Mixin(LevelRenderer.class)
public abstract class DevelopmentLevelRendererMixin {
    @Shadow @Final private it.unimi.dsi.fastutil.objects.ObjectArrayList<net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection> visibleSections;
    @Inject(method="prepareChunkRenders",at=@At("HEAD")) private void anneal$prepareBegin(CallbackInfoReturnable<ChunkSectionsToRender> ci){StageProfiler.begin(StageProfiler.PREPARE);StageProfiler.visibleSections=visibleSections.size();}
    @Inject(method="compileSections",at=@At("HEAD")) private void anneal$compileBegin(CallbackInfo ci){StageProfiler.begin(StageProfiler.COMPILE);}
    @Inject(method="compileSections",at=@At("RETURN")) private void anneal$compileEnd(CallbackInfo ci){StageProfiler.end(StageProfiler.COMPILE);}
}
