package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.anneal.client.play.VerifyPins;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Pixel checks: the enchantment glint's clock, pinned while a check runs (VerifyPins.pin). */
@Mixin(TextureTransform.class)
public abstract class VerifyGlintMixin {
    @WrapOperation(method = "setupGlintTexturing", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Util;getMillis()J"))
    private static long anneal$pinnedGlint(Operation<Long> original) {
        return VerifyPins.glintMillis(original.call());
    }
}
