package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.anneal.client.text.NameTagMemo;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** nametag_memo: the base name tag is the memoized display name while its inputs are unchanged (renderers that override getNameTag stay vanilla). */
@Mixin(EntityRenderer.class)
public abstract class NameTagRendererMixin {
    @WrapOperation(method = "getNameTag", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getDisplayName()Lnet/minecraft/network/chat/Component;"))
    private Component anneal$stableNameTag(Entity entity, Operation<Component> original) {
        Component cached = NameTagMemo.cached(entity);
        if (cached != null) return cached;
        return NameTagMemo.store(entity, original.call(entity));
    }
}
