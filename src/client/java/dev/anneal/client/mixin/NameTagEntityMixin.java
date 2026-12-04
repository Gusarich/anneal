package dev.anneal.client.mixin;

import dev.anneal.client.text.NameTagMemo;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** nametag_memo: each entity carries its memoized name-tag component and upside-down string (render thread). */
@Mixin(Entity.class)
public abstract class NameTagEntityMixin implements NameTagMemo.Holder {
    @Unique private NameTagMemo.Entry anneal$nameTagEntry;
    @Unique private NameTagMemo.Upside anneal$upsideEntry;

    @Override public NameTagMemo.Entry anneal$nameTag() { return anneal$nameTagEntry; }
    @Override public void anneal$nameTag(NameTagMemo.Entry entry) { anneal$nameTagEntry = entry; }
    @Override public NameTagMemo.Upside anneal$upside() { return anneal$upsideEntry; }
    @Override public void anneal$upside(NameTagMemo.Upside upside) { anneal$upsideEntry = upside; }
}
