package dev.anneal.client.particle;

import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

/**
 * particle_fast's light table: {@code Particle.getLightCoords}'s base value per block, shared by the particles of one
 * extraction pass (one owner thread).
 *
 * <p>Vanilla's base (26.3 {@code Particle.java:185-188}) is {@code BlockPos pos = BlockPos.containing(x, y, z);
 * return level.hasChunkAt(pos) ? LightCoordsUtil.getLightCoords(level, pos) : 15728640}: a function of the level and
 * the block position only ({@code BlockPos.containing} is {@code new BlockPos(Mth.floor(x), Mth.floor(y), Mth.floor(z))},
 * {@code BlockPos.java:85-87}). It reads the block state ({@code Level.getBlockState}, {@code LightCoordsUtil.java:105-120})
 * and the sky and block light ({@code BlockAndLightGetter.getBrightness} -> {@code LightEngine.getLightValue} ->
 * {@code LayerLightSectionStorage.visibleSectionData}). During a frame's extraction nothing changes the block states or
 * the chunk set: packets, block updates, chunk loads and client ticks run on the render thread, which is busy
 * extracting. The light can change: the light
 * thread publishes a new {@code visibleSectionData} (LightThread). A published map is never written again: it is a copy,
 * and a section's {@code DataLayer} is copied before its first write after a publish ({@code
 * LayerLightSectionStorage.getDataLayerToWrite}, {@code swapSectionMap}, 26.3 {@code LayerLightSectionStorage.java:76-97,
 * 263-269}). So the base value is a function of (level, x, y, z, sky map, block map), and the table is keyed by exactly
 * that: entries carry the full block coordinates (no packing, so no aliasing far away), and a generation that changes at
 * every pass, at every level change and whenever either published map is a different object than at the last lookup. A
 * lookup compares both map references first; a hit returns the value vanilla's own code computed for the same block under
 * the same maps. A miss runs vanilla's statements ({@link #vanilla}).
 *
 * <p>Not thread-safe: the owner thread only (ParticleFast checks). {@link Source} is the seam the contracts use.
 */
public final class ParticleLight {
    /**
     * What the table caches: the published light maps (identity) and vanilla's base value. The level is the particle's
     * {@code ClientLevel}; the table itself only compares it by identity.
     */
    public interface Source {
        @Nullable Object skyMap();
        @Nullable Object blockMap();
        int light(Object level, int x, int y, int z);
        /** Binds the source to a level (its light engine's storages); false: the maps cannot be read, do not cache. */
        boolean bind(Object level);
        /** Drops the bound level's storages (between passes nothing keeps a level alive). */
        default void release() {}
    }

    static final int STRIDE = 5;   // generation, x, y, z, value
    static final int INITIAL = 1 << 10, MAX = 1 << 16;

    private final Source source;
    private int[] table = new int[INITIAL * STRIDE];
    private int mask = INITIAL - 1;
    private int gen = 1, used;
    private @Nullable Object level;
    private boolean bound;
    private @Nullable Object sky, block;
    /** Self-check: hits still to compare with vanilla in this pass. */
    int checksLeft;

    long lookups, hits, misses, generations, epochs, grows, full, unbound, checks, checkSkipped, mismatches;
    int peakUsed;
    @Nullable String firstMismatch;

    public ParticleLight(Source source) {
        this.source = source;
    }

    /** A new pass: nothing of the previous pass is reused (block states may have changed since). */
    public void beginPass(int checks) {
        nextGeneration();
        checksLeft = checks;
    }

    /** The pass is over: forget the level and its light maps, so a level left behind is not kept alive. */
    public void endPass() {
        level = null;
        bound = false;
        sky = null;
        block = null;
        source.release();
    }

    /** Vanilla's base value for the particle at (x, y, z) in {@code level}. */
    public int get(Object level, double x, double y, double z) {
        lookups++;
        if (level != this.level) {
            this.level = level;
            bound = level != null && source.bind(level);
            sky = bound ? source.skyMap() : null;
            block = bound ? source.blockMap() : null;
            nextGeneration();
        }
        int bx = Mth.floor(x), by = Mth.floor(y), bz = Mth.floor(z);
        if (!bound) {
            unbound++;
            return source.light(level, bx, by, bz);
        }
        Object s = source.skyMap(), b = source.blockMap();
        if (s != sky || b != block) {
            if (sky != null || block != null) epochs++;
            sky = s;
            block = b;
            nextGeneration();
        }
        int[] t = table;
        int m = mask, g = gen;
        int slot = hash(bx, by, bz) & m;
        while (true) {
            int i = slot * STRIDE;
            if (t[i] != g) break;
            if (t[i + 1] == bx && t[i + 2] == by && t[i + 3] == bz) {
                hits++;
                int v = t[i + 4];
                if (checksLeft > 0) check(level, bx, by, bz, v);
                return v;
            }
            slot = (slot + 1) & m;
        }
        misses++;
        int v = source.light(level, bx, by, bz);
        if (used * 2 >= mask + 1) {
            if (mask + 1 >= MAX) {
                full++;
                return v;   // at the cap: computed, not stored
            }
            grow();
            t = table;
            m = mask;
            slot = hash(bx, by, bz) & m;
            while (t[slot * STRIDE] == g) slot = (slot + 1) & m;
        }
        int i = slot * STRIDE;
        t[i] = g;
        t[i + 1] = bx;
        t[i + 2] = by;
        t[i + 3] = bz;
        t[i + 4] = v;
        if (++used > peakUsed) peakUsed = used;
        return v;
    }

    /** Self-check of one hit: vanilla's value now, unless a map was published meanwhile (then nothing is compared). */
    private void check(Object level, int bx, int by, int bz, int cached) {
        checksLeft--;
        int fresh = source.light(level, bx, by, bz);
        if (source.skyMap() != sky || source.blockMap() != block) {
            checkSkipped++;
            return;
        }
        checks++;
        if (fresh != cached) {
            mismatches++;
            if (firstMismatch == null)
                firstMismatch = "light at " + bx + "," + by + "," + bz + ": cached " + cached + ", vanilla " + fresh;
        }
    }

    /** Mismatches since the last call (ParticleFast switches itself off on any). */
    long takeMismatches() {
        long m = mismatches;
        mismatches = 0;
        return m;
    }

    private void nextGeneration() {
        generations++;
        used = 0;
        if (++gen == Integer.MAX_VALUE) {   // after about 2^31 passes: start over with an empty table
            Arrays.fill(table, 0);
            gen = 1;
        }
    }

    private void grow() {
        grows++;
        int[] old = table;
        int g = gen, oldSlots = mask + 1, slots = oldSlots * 2, m = slots - 1;
        int[] t = new int[slots * STRIDE];
        for (int s = 0; s < oldSlots; s++) {
            int i = s * STRIDE;
            if (old[i] != g) continue;
            int slot = hash(old[i + 1], old[i + 2], old[i + 3]) & m;
            while (t[slot * STRIDE] == g) slot = (slot + 1) & m;
            System.arraycopy(old, i, t, slot * STRIDE, STRIDE);
        }
        table = t;
        mask = m;
    }

    static int hash(int x, int y, int z) {
        int h = x * 0x9E3779B1 + y * 0x7FEB352D + z * 0x846CA68B;
        h ^= h >>> 16;
        h *= 0x85EBCA6B;
        return h ^ (h >>> 13);
    }

    int capacity() { return mask + 1; }

    /** Contracts: jump close to the generation wrap. */
    void setGenerationForTests(int g) {
        gen = g;
        used = 0;
    }

    /**
     * Vanilla's base value, its statements unchanged (26.3 {@code Particle.java:185-188}); the block position is
     * {@code BlockPos.containing}'s (the caller floors with {@code Mth.floor}).
     */
    @SuppressWarnings("deprecation")
    public static int vanilla(ClientLevel level, int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        return level.hasChunkAt(pos) ? LightCoordsUtil.getLightCoords(level, pos) : 15728640;
    }
}
