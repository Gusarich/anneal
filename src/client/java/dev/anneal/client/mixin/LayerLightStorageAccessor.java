package dev.anneal.client.mixin;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LayerLightSectionStorage.class)
public interface LayerLightStorageAccessor {
    @Accessor("columnsWithSources")
    LongSet anneal$columnsWithSources();
}
