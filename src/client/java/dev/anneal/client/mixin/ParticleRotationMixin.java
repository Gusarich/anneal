package dev.anneal.client.mixin;

import dev.anneal.client.particle.ParticleFast;
import net.minecraft.client.particle.SingleQuadParticle;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** particle_fast: {@code SingleQuadParticle.extract}'s rotation is one reused quaternion, reset (ParticleFast has the argument). */
@Mixin(SingleQuadParticle.class)
public abstract class ParticleRotationMixin {
    @Redirect(method = "extract", at = @At(value = "NEW", target = "()Lorg/joml/Quaternionf;"))
    private Quaternionf anneal$rotation() {
        return ParticleFast.rotation();
    }
}
