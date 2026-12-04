package dev.anneal.client.mixin;

import dev.anneal.client.flow.SectionGrid;
import dev.anneal.client.play.PlayStages;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Camera moves update only the grid cells whose section changes (SectionGrid); vanilla's full pass otherwise. */
@Mixin(RotatingSectionStorage.class)
public abstract class RotatingSectionStorageMixin<T extends RotatingSectionStorage.Value> {
    @Shadow @Final private int radius;
    @Shadow @Final private int minY;
    @Shadow @Final private int sectionGridSizeY;
    @Shadow private SectionPos centerSectionPos;
    @Shadow public abstract @Nullable T getValue(int sectionX, int sectionY, int sectionZ);
    @Unique private int anneal$verifiedMoves;

    @Inject(method = "repositionCenter", at = @At("HEAD"), cancellable = true)
    private void anneal$incremental(SectionPos next, CallbackInfoReturnable<Boolean> cir) {
        SectionPos previous = this.centerSectionPos;
        if (next.equals(previous)) return;   // vanilla returns false
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.begin(PlayStages.GRID);
        if (!SectionGrid.incrementalMove(previous, next, this.radius)) {
            SectionGrid.recordFullPass();
            return;   // vanilla's full pass; the stage ends at RETURN
        }
        long start = System.nanoTime();
        int touched = SectionGrid.move(this.radius, this.minY, this.sectionGridSizeY, previous, next, this::getValue);
        this.centerSectionPos = next;
        if (dev.anneal.BuildProfile.DEVELOPMENT && this.anneal$verifiedMoves < SectionGrid.VERIFY_MOVES) {
            this.anneal$verifiedMoves++;
            SectionGrid.verify(this.radius, this.minY, this.sectionGridSizeY, next, this::getValue);
        }
        SectionGrid.recordIncremental(touched, System.nanoTime() - start);
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.end(PlayStages.GRID);
        cir.setReturnValue(true);
    }

    @Inject(method = "repositionCenter", at = @At("RETURN"))
    private void anneal$fullPassEnd(SectionPos next, CallbackInfoReturnable<Boolean> cir) {
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.end(PlayStages.GRID);
    }
}
