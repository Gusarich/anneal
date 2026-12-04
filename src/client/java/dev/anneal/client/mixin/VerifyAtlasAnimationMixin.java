package dev.anneal.client.mixin;

import dev.anneal.client.play.VerifyPins;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Pinned 26.3 atlas animation phase for explicitly requested correctness cases.
 * The world tick freeze does not freeze the client texture manager. */
@Mixin(SpriteContents.AnimationState.class)
abstract class VerifyAtlasAnimationMixin implements VerifyPins.AtlasPhaseControl {
    @Shadow private int frame;
    @Shadow private int subFrame;
    @Shadow private boolean isDirty;

    @Unique @Override public void anneal$resetAtlasPhase(){
        boolean changed=frame!=0||subFrame!=0;
        frame=0;subFrame=0;isDirty=true;
        VerifyPins.resetAtlasState(changed);
    }

    @Inject(method="tick",at=@At("HEAD"),cancellable=true)
    private void anneal$fixedAtlasPhase(CallbackInfo callback){
        if(!VerifyPins.fixedAtlasAnimation())return;
        boolean reset=frame!=0||subFrame!=0;
        frame=0;subFrame=0;
        // A phase reset needs one upload of frame zero at every mip. Once
        // uploaded, a non-interpolated sprite must not stay perpetually dirty.
        // Initial contents are uploaded by TextureAtlas before its first tick.
        isDirty=reset;
        VerifyPins.pinnedAtlasTick(reset);
        callback.cancel();
    }
}
