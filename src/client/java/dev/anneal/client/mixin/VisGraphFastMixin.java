package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.anneal.client.flow.VisGraphFast;
import java.util.BitSet;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * visgraph_fast (VisGraphFast): {@code VisGraph.resolve} on a compile thread. Off: vanilla's resolve, untouched. On: the
 * two cheap branches still run vanilla's code; the flood branch runs the allocation-free row or cell flood (or a cache hit)
 * and every {@code visgraph_fast_check}-th one also runs vanilla's and returns it. {@code setOpaque} is not hooked.
 */
@Mixin(VisGraph.class)
public abstract class VisGraphFastMixin {
    @Shadow @Final private BitSet bitSet;
    @Shadow private int empty;

    @WrapMethod(method = "resolve")
    private VisibilitySet anneal$resolve(Operation<VisibilitySet> original) {
        if (!VisGraphFast.enabled()) return original.call();
        return VisGraphFast.resolve(this.bitSet, this.empty, original);
    }
}
