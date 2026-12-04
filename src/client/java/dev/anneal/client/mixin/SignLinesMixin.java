package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.anneal.client.blockentity.SignLines;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.AbstractSignRenderer;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** sign_lines: an EMPTY sign line is neither measured nor submitted (SignLines has the exactness argument). */
@Mixin(AbstractSignRenderer.class)
public abstract class SignLinesMixin {
    @WrapOperation(method = "submitSignText", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/Font;width(Lnet/minecraft/util/FormattedCharSequence;)I"))
    private int anneal$emptyLineWidth(Font font, FormattedCharSequence line, Operation<Integer> original) {
        return SignLines.skip(line) ? 0 : original.call(font, line);   // 0: vanilla's width of EMPTY; it feeds only the skipped submit
    }

    @WrapOperation(method = "submitSignText", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/SubmitNodeCollector;submitText(Lcom/mojang/blaze3d/vertex/PoseStack;FFLnet/minecraft/util/FormattedCharSequence;ZLnet/minecraft/client/gui/Font$DisplayMode;IIII)V"))
    private void anneal$skipEmptyLine(SubmitNodeCollector collector, PoseStack poseStack, float x, float y, FormattedCharSequence line,
                                      boolean dropShadow, Font.DisplayMode mode, int light, int color, int background, int outline,
                                      Operation<Void> original) {
        if (SignLines.skip(line)) {
            SignLines.countSkipped();
            return;
        }
        if (SignLines.enabled()) SignLines.countSubmitted();
        original.call(collector, poseStack, x, y, line, dropShadow, mode, light, color, background, outline);
    }
}
