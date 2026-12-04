package dev.anneal.client.flow;

import dev.anneal.client.mixin.LayerLightStorageAccessor;
import dev.anneal.client.mixin.LevelLightEngineAccessor;
import dev.anneal.client.mixin.LightEngineStorageAccessor;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;

/** Reads an idle client light engine's light-on columns, matching {@code LevelLightEngine.lightOnInColumn}. */
final class LightEngineAccess {
    private LightEngineAccess() {}

    static List<Long> columnsWithLightOn(LevelLightEngine engine) {
        var access = (LevelLightEngineAccessor) engine;
        LongSet block = columns(access.anneal$blockEngine());
        LongSet sky = columns(access.anneal$skyEngine());
        var out = new ArrayList<Long>();
        if (block == null) return out;   // no block engine: vanilla answers true everywhere; the mirror is not consulted for it
        var it = block.iterator();
        while (it.hasNext()) {
            long column = it.nextLong();
            if (sky == null || sky.contains(column)) out.add(column);
        }
        return out;
    }

    private static LongSet columns(LightEngine<?, ?> engine) {
        if (engine == null) return null;
        var storage = ((LightEngineStorageAccessor) engine).anneal$storage();
        return new LongOpenHashSet(((LayerLightStorageAccessor) storage).anneal$columnsWithSources());
    }
}
