package dev.anneal.client.mixin;

import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * particle_fast: the published light map (a volatile field, replaced by a fresh copy at each publish and never written
 * afterwards), compared by identity to tell whether the light changed.
 */
@Mixin(LayerLightSectionStorage.class)
public interface ParticleLightMapAccessor {
    @Accessor("visibleSectionData")
    DataLayerStorageMap<?> anneal$visibleSectionData();
}
