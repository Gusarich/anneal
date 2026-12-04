package dev.anneal.client.mixin;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
@Mixin(SectionRenderDispatcher.class)
public class SectionDispatcherMixin {
    @Inject(method="dispose",at=@At("HEAD")) private void anneal$releaseFaces(CallbackInfo ci){dev.anneal.client.metal.NativeTerrainUpdates.invalidate();}
}
