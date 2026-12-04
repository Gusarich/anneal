package dev.anneal.client.mixin;

import dev.anneal.client.particle.ParticleFast;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.QuadParticleGroup;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** particle_fast: the single-quad group's extraction loop, run by ParticleFast inside its window (one call per frame). */
@Mixin(QuadParticleGroup.class)
public abstract class ParticleGroupFastMixin {
    @Shadow @Final private ParticleRenderType particleType;
    @Shadow @Final private QuadParticleRenderState particleTypeRenderState;

    @Inject(method = "extractRenderState", at = @At("HEAD"), cancellable = true)
    private void anneal$fastExtract(Frustum frustum, Camera camera, float partialTickTime, CallbackInfoReturnable<ParticleGroupRenderState> cir) {
        if (ParticleFast.enabled()) {
            cir.setReturnValue(ParticleFast.extract(((ParticleGroupAccessor) (Object) this).anneal$particles(), this.particleTypeRenderState,
                this.particleType, frustum, camera, partialTickTime));
        }
    }
}
