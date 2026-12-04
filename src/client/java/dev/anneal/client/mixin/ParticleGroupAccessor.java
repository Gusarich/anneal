package dev.anneal.client.mixin;

import java.util.Queue;
import net.minecraft.client.particle.ParticleGroup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** particle_fast: a group's live particle queue (iterated in vanilla's order by ParticleFast.extract). */
@Mixin(ParticleGroup.class)
public interface ParticleGroupAccessor {
    @Accessor("particles")
    Queue<?> anneal$particles();
}
