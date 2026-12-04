package dev.anneal.client.mixin;

import dev.anneal.client.metal.VisibleSections;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** be_filter: block-entity extraction walks only visible sections whose flag says they may have block entities. */
@Mixin(LevelExtractor.class)
public abstract class BlockEntityWalkMixin {
    @Redirect(method = "extractVisibleBlockEntities", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;visibleSections()Lit/unimi/dsi/fastutil/objects/ObjectArrayList;"))
    private ObjectArrayList<SectionRenderDispatcher.RenderSection> anneal$filtered(LevelRenderer renderer) {
        var visible = renderer.visibleSections();
        if (!VisibleSections.beFilter()) return visible;
        return VisibleSections.blockEntitySections(visible, s -> ((SectionRenderDispatcher.RenderSection) s).index,
            s -> !((SectionRenderDispatcher.RenderSection) s).getSectionMesh().getRenderableBlockEntities().isEmpty());
    }
}
