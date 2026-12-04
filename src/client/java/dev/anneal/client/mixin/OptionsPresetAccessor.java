package dev.anneal.client.mixin;

import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Vanilla's "applying a graphics preset" flag: while it is set, changing an option does not switch the preset to
 * Custom. A guided test sets render distance with it set, so a test never changes the user's saved preset.
 */
@Mixin(Options.class)
public interface OptionsPresetAccessor {
    @Accessor("isApplyingGraphicsPreset") boolean anneal$applyingPreset();
    @Accessor("isApplyingGraphicsPreset") void anneal$setApplyingPreset(boolean applying);
}
