package dev.anneal.client.mixin;

import dev.anneal.client.particle.ParticleQuads;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** particle_fast: the private particle storage's arrays, read by ParticleQuads (12 floats and 2 ints per particle). */
@Mixin(targets = "net.minecraft.client.renderer.state.level.QuadParticleRenderState$Storage")
public abstract class QuadParticleStorageMixin implements ParticleQuads.StorageView {
    @Shadow private float[] floatValues;
    @Shadow private int[] intValues;
    @Shadow private int currentParticleIndex;

    @Override public float[] anneal$floats() { return this.floatValues; }
    @Override public int[] anneal$ints() { return this.intValues; }
    @Override public int anneal$count() { return this.currentParticleIndex; }
}
