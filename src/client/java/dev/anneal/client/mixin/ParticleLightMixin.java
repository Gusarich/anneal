package dev.anneal.client.mixin;

import dev.anneal.client.particle.ParticleFast;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * particle_fast: the base light lookup answers from the per-pass table (ParticleLight has the exactness argument), and
 * the extraction loop reads the tick position through {@link ParticleFast.Positioned}.
 */
@Mixin(Particle.class)
public abstract class ParticleLightMixin implements ParticleFast.Positioned {
    @Shadow @Final protected ClientLevel level;
    @Shadow protected double x;
    @Shadow protected double y;
    @Shadow protected double z;

    @Override public double anneal$x() { return this.x; }
    @Override public double anneal$y() { return this.y; }
    @Override public double anneal$z() { return this.z; }

    /**
     * Inside a particle_fast extraction pass (its owner thread): the table's value for this block. Otherwise vanilla's
     * body, unchanged (26.3 {@code Particle.java:185-188}). Subclasses that override this call {@code super}.
     *
     * @author Anneal
     * @reason particle_fast's light table, without a CallbackInfo per particle
     */
    @Overwrite
    @SuppressWarnings("deprecation")
    protected int getLightCoords(float a) {
        if (ParticleFast.lightActive()) return ParticleFast.light(this.level, this.x, this.y, this.z);
        BlockPos pos = BlockPos.containing(this.x, this.y, this.z);
        return this.level.hasChunkAt(pos) ? LightCoordsUtil.getLightCoords(this.level, pos) : 15728640;
    }
}
