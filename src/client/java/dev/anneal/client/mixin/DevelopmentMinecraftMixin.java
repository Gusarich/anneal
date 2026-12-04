package dev.anneal.client.mixin;
import dev.anneal.client.bench.FrameCapture;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
/** Included only in developer jars. */
@Mixin(Minecraft.class)
public abstract class DevelopmentMinecraftMixin {
    @Inject(method="renderFrame(Z)V",at=@At("HEAD"))
    private void anneal$recordStart(boolean renderLevel,CallbackInfo ci){
        dev.anneal.client.play.PlayRecorder.frameStart(System.nanoTime());
        FrameCapture.beginFrame();
        dev.anneal.client.bench.CameraScenario.beforeFrame();
    }
    @Inject(method="renderFrame(Z)V",at=@At("RETURN"))
    private void anneal$recordEnd(boolean renderLevel,CallbackInfo ci){
        dev.anneal.client.play.PlayRecorder.frameEnd(System.nanoTime());
        FrameCapture.endFrame();
    }
}
