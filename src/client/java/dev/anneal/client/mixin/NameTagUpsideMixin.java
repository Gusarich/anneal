package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.anneal.client.text.NameTagMemo;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** nametag_memo: the custom name's string for the Dinnerbone/Grumm check, per component and language. */
@Mixin(LivingEntityRenderer.class)
public abstract class NameTagUpsideMixin {
    @WrapOperation(method = "isEntityUpsideDown", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/chat/Component;getString(I)Ljava/lang/String;"))
    private String anneal$memoUpsideName(Component name, int maxLength, Operation<String> original, @Local(argsOnly = true) LivingEntity mob) {
        String cached = NameTagMemo.upside(mob, name);
        if (cached != null) return cached;
        String s = original.call(name, maxLength);
        NameTagMemo.upsideComputed(mob, name, s);
        return s;
    }
}
