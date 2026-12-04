package dev.anneal.client.flow;

import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import net.minecraft.core.SectionPos;

/**
 * The per-extraction column memo of {@code SectionUpdateTracker.hasAllNeighbors} (NeighborReadyCacheMixin): the answer
 * depends only on the section's column (8 neighbouring chunks loaded and lit), and chunk loads and light changes reach the
 * render thread between extractions, so within one extraction a column's first answer is every later one. Render thread
 * only.
 */
public final class NeighborReady {
    private NeighborReady() {}

    private static final Long2BooleanOpenHashMap READY = new Long2BooleanOpenHashMap();
    private static long cachedFrame = -1;

    /** 1 or 0: this extraction's answer for the section's column; -1: not known yet. Starts a new memo per extraction. */
    public static int lookup(long sectionNode) {
        long frame = FrameEpoch.extractions;
        if (cachedFrame != frame) {
            READY.clear();
            cachedFrame = frame;
        }
        long column = SectionPos.getZeroNode(sectionNode);
        return READY.containsKey(column) ? (READY.get(column) ? 1 : 0) : -1;
    }

    /** Remembers the answer vanilla computed for the section's column. */
    public static void store(long sectionNode, boolean ready) {
        READY.put(SectionPos.getZeroNode(sectionNode), ready);
    }
}
