package dev.anneal.client.flow;

import com.google.gson.JsonObject;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.play.PlayStages;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.core.SectionPos;

/**
 * Incremental camera moves for vanilla's section grids.
 *
 * <p>26.3 keeps the render sections ({@code ViewArea}) and the dirty flags ({@code SectionUpdateTracker})
 * in {@code RotatingSectionStorage}, a ring over the render distance. Each time the camera enters a new
 * section, {@code repositionCenter} visits every cell of the grid: (2r+1)² × height cells, two pointer
 * reads each, about 101,000 cells at render distance 32. That includes vertical moves, which change
 * nothing.
 *
 * <p>A cell's section only changes when its column's x or z representative changes, so a move of d
 * sections touches d slabs instead of the whole grid. {@link #move} visits only those columns, in
 * vanilla's order (x, then z, then y), and applies vanilla's test-and-set to each cell. Exactness rests on
 * one invariant: before a move, every cell holds the section vanilla's last pass assigned it. The first
 * placement, moves of a whole grid width or more, and the disabled mode run vanilla's own loop, which
 * establishes it. Nothing else assigns cell sections in 26.3. Development builds check the first
 * {@value #VERIFY_MOVES} incremental moves against the full assignment. Any mismatch is corrected the way vanilla would,
 * logged, and the incremental path is turned off for the session.
 */
public final class SectionGrid {
    /**
     * Development builds check the first four incremental moves against the full assignment.
     * Bound this startup check because it scans the entire grid; later moves
     * retain the same checked invariant without repeated full-grid work.
     */
    public static final int VERIFY_MOVES = 4;
    private static volatile boolean enabled = true;
    private static String disabledReason;
    private static String noticeFailure = "";
    private static long moves, fullPasses, cellsTouched, nanos, maxNanos, verified, mismatches;

    /** The cell value at a section inside the grid's current (previous) window. */
    public interface Cells<T extends RotatingSectionStorage.Value> {
        T at(int sectionX, int sectionY, int sectionZ);
    }

    private SectionGrid() {}

    public static void configure(JsonObject json) {
        if (dev.anneal.BuildProfile.DEVELOPMENT)
            enabled = !json.has("incremental_sections") || json.get("incremental_sections").getAsBoolean();
    }

    public static boolean enabled() { return (!dev.anneal.BuildProfile.DEVELOPMENT || enabled) && disabledReason == null; }

    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) enabled = on; }

    /**
     * Moves a grid from {@code previous} to {@code next} (both real centres, x and z within a grid width).
     * Returns the number of cells visited. Render thread.
     */
    public static <T extends RotatingSectionStorage.Value> int move(int radius, int minY, int height, SectionPos previous, SectionPos next, Cells<T> cells) {
        int size = 2 * radius + 1, touched = 0;
        if (previous.x() == next.x() && previous.z() == next.z()) return 0;   // vertical move: no cell changes
        int lowX0 = previous.x() - radius, lowZ0 = previous.z() - radius;
        int lowX1 = next.x() - radius, lowZ1 = next.z() - radius;
        for (int gridX = 0; gridX < size; gridX++) {
            int oldX = lowX0 + Math.floorMod(gridX - lowX0, size);
            int newX = lowX1 + Math.floorMod(gridX - lowX1, size);
            boolean xMoved = oldX != newX;
            for (int gridZ = 0; gridZ < size; gridZ++) {
                int oldZ = lowZ0 + Math.floorMod(gridZ - lowZ0, size);
                int newZ = lowZ1 + Math.floorMod(gridZ - lowZ1, size);
                if (!xMoved && oldZ == newZ) continue;
                for (int gridY = 0; gridY < height; gridY++) {
                    int y = minY + gridY;
                    T value = cells.at(oldX, y, oldZ);   // cell (gridX, gridY, gridZ)
                    long node = SectionPos.asLong(newX, y, newZ);
                    if (value.getSectionNode() != node) value.setSectionNode(node);
                    touched++;
                }
            }
        }
        return touched;
    }

    /** Whether a move from {@code previous} to {@code next} may take the incremental path. */
    public static boolean incrementalMove(SectionPos previous, SectionPos next, int radius) {
        if (!enabled() || previous.x() == Integer.MIN_VALUE) return false;
        long size = 2L * radius + 1;
        return Math.abs((long) next.x() - previous.x()) < size && Math.abs((long) next.z() - previous.z()) < size;
    }

    /**
     * After a move: every cell of the window around {@code center} must hold its own section. Corrects
     * and reports any that do not. Returns the number of mismatches.
     */
    public static <T extends RotatingSectionStorage.Value> int verify(int radius, int minY, int height, SectionPos center, Cells<T> cells) {
        int bad = 0;
        for (int x = center.x() - radius; x <= center.x() + radius; x++)
            for (int z = center.z() - radius; z <= center.z() + radius; z++)
                for (int y = minY; y < minY + height; y++) {
                    T value = cells.at(x, y, z);
                    long node = SectionPos.asLong(x, y, z);
                    if (value.getSectionNode() != node) {
                        value.setSectionNode(node);
                        bad++;
                    }
                }
        verified++;
        if (bad > 0) {
            mismatches += bad;
            if (disabledReason == null) {
                disabledReason = bad + " cells disagreed with vanilla's full pass at " + center;
                try { dev.anneal.client.support.Notices.warn("section-grid", "Incremental section updates are off for this session", disabledReason); }
                catch (RuntimeException | LinkageError reporting) { noticeFailure = reporting.toString(); }
                AnnealClient.LOGGER.error("Anneal incremental section grid: {} cells disagreed with the full pass after a move to {}; corrected, incremental moves off for this session",
                        bad, center);
            }
        }
        return bad;
    }

    public static void recordIncremental(int touched, long tookNanos) {
        moves++;
        cellsTouched += touched;
        nanos += tookNanos;
        if (tookNanos > maxNanos) maxNanos = tookNanos;
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.count(PlayStages.GRID_MOVES);
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.add(PlayStages.GRID_CELLS, touched);
    }

    public static void recordFullPass() {
        fullPasses++;
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.count(PlayStages.GRID_FULL);
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", !dev.anneal.BuildProfile.DEVELOPMENT || enabled);
        o.addProperty("active", enabled());
        if (disabledReason != null) o.addProperty("disabled_reason", disabledReason);
        o.addProperty("notice_failure", noticeFailure);
        o.addProperty("incremental_moves", moves);
        o.addProperty("full_passes", fullPasses);
        o.addProperty("cells_touched", cellsTouched);
        o.addProperty("incremental_ms", nanos / 1e6);
        o.addProperty("max_move_ms", maxNanos / 1e6);
        o.addProperty("verified_moves", verified);
        o.addProperty("mismatched_cells", mismatches);
        return o;
    }
}
