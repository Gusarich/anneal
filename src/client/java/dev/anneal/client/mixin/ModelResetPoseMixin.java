package dev.anneal.client.mixin;

import java.util.List;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * {@code Model.resetPose} without an iterator per call: vanilla's for-each over the immutable part list allocated one
 * per model per frame. Same parts, same order.
 */
@Mixin(Model.class)
public abstract class ModelResetPoseMixin {
    @Shadow @Final private List<ModelPart> allParts;

    /**
     * @author Anneal
     * @reason an indexed loop instead of an iterator allocation per call
     */
    @Overwrite
    public final void resetPose() {
        List<ModelPart> parts = this.allParts;
        for (int i = 0, n = parts.size(); i < n; i++) parts.get(i).resetPose();
    }
}
