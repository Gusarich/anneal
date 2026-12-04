package dev.anneal.client.flow;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.BitSet;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.core.Direction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code visgraph_fast} (compile workers only): the flood of {@code VisGraph.resolve} without
 * allocation, as a row flood or a cell flood, with an exact result cache keyed by the whole opaque bitmap.
 *
 * <p><b>Vanilla</b> (26.3 {@code VisGraph}, lines 56-128): {@code SectionCompiler.compile} (line 59, 79, 129) marks every
 * {@code isSolidRender} cell opaque in a {@code BitSet(4096)} indexed {@code x | z << 4 | y << 8} and counts the rest in
 * {@code empty}. {@code resolve} returns a new {@code VisibilitySet}: all true when fewer than 256 cells are opaque, all
 * false when none is empty, else for each of the 1,352 edge cells in vanilla's order that is neither opaque nor flooded it
 * floods the cell's 6-connected component of open cells ({@code IntArrayFIFOQueue}, the visited cells set in the same
 * BitSet), collects the faces the component's cells lie on ({@code EnumSet}) and adds every ordered pair of those faces
 * ({@code VisibilitySet.add}: both orders and the diagonal).
 *
 * <p><b>Here</b> the two cheap branches stay vanilla's own code (so their {@code setAll} results are vanilla's objects).
 * For the flood branch the opaque words are read once ({@code BitSet.toLongArray}, the only allocation besides the
 * result) and one of two allocation-free floods runs on per-thread scratch:
 * <ul>
 * <li><i>Row flood</i> (the word-parallel path): the 256 rows of 16 cells along x as 16-bit masks; a component grows row by
 * row from a stack, each visit closing its seeds to whole open runs with shift-and-mask fills and passing the run to the
 * four neighbour rows (z +- 1, y +- 1) as their seeds.</li>
 * <li><i>Cell flood</i> (the scalar path): vanilla's breadth-first flood over cells with a reused {@code int[4096]} queue,
 * a visited bitmap and a 6-bit face mask instead of the {@code EnumSet}.</li>
 * </ul>
 * A cheap heuristic picks one ({@link #pick}): the cell flood where almost every open x-run is a single cell (lattices,
 * 1-wide shafts, isolated pockets), and the row flood elsewhere. Both return the union, over
 * components touching an edge, of the outer products of their face masks. That
 * is exactly the bit set vanilla's {@code add} calls leave, and that is all the result depends on: the component order,
 * the cell order inside a flood and which edge cell starts a component do not change a component's cells or face mask.
 * Seeds are any open, unvisited edge cells (vanilla visits every edge cell, so every component touching an edge is flooded
 * once either way); a component touching no edge is never visited, as in vanilla. Once every pair is set (some component
 * touches all six faces) nothing can change and the flood stops.
 *
 * <p>The result is built with vanilla's own {@code VisibilitySet.set(d1, d2, true)} for each set pair, so its internal
 * {@code BitSet} holds the same bits as vanilla's (one word, same {@code wordsInUse}).
 *
 * <p><b>Cache</b> ({@code visgraph_fast_cache}, on with the feature): 2,048 direct-mapped slots keyed by a hash of the
 * opaque words, each holding the whole bitmap; a hit needs the stored bitmap equal word for word, so a recompile with
 * unchanged opacity (light, block entities, other layers) skips the flood exactly. Slots are guarded by optimistic stamps
 * (a torn read is a miss, a busy slot is not written).
 *
 * <p><b>Self-check</b> ({@code visgraph_fast_check} N, default 64; 0 = off): every N-th flood resolve on each thread also
 * runs vanilla's {@code resolve} (after the fast result is computed: vanilla's flood consumes the bitmap) and returns
 * vanilla's object. A different 36-bit result logs one line, switches the feature off and keeps the reason. The same checks
 * time both paths, so the diagnostics carry measured microseconds per resolve, vanilla against fast, from real sections.
 */
public final class VisGraphFast {
    private VisGraphFast() {}

    private static final Logger LOG = LoggerFactory.getLogger("anneal");

    // ------------------------------------------------------------------ switches

    private static volatile boolean enabled = false;
    private static volatile boolean cacheEnabled = true;
    // Sample one flood in 64 per worker; the sampled result returns vanilla visibility.
    private static final int CHECK_PERIOD = 64;
    private static volatile int checkEvery = CHECK_PERIOD;
    static volatile String disabledReason = "", firstMismatch = "";
    private static volatile String noticeFailure = "";
    private static long noticeEpoch;

    public static synchronized void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) {
            applyEnabled(true);
            checkEvery = CHECK_PERIOD;
            cacheEnabled = true;
            return;
        }
        if (json.has("visgraph_fast")) {
            var v = json.get("visgraph_fast");
            if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("visgraph_fast must be boolean");
            setEnabled(v.getAsBoolean());
        } else setEnabled(false);
        if (json.has("visgraph_fast_check")) {
            var v = json.get("visgraph_fast_check");
            if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("visgraph_fast_check must be a number");
            checkEvery = clampCheck(v.getAsDouble());
        } else checkEvery = CHECK_PERIOD;
        if (json.has("visgraph_fast_cache")) {
            var v = json.get("visgraph_fast_cache");
            if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("visgraph_fast_cache must be boolean");
            cacheEnabled = v.getAsBoolean();
        } else cacheEnabled = true;
    }

    static int clampCheck(double v) { return (int) Math.max(0, Math.min(4096, Math.rint(v))); }

    public static boolean enabled() { return enabled; }

    public static synchronized void setEnabled(boolean on) {
        if (dev.anneal.BuildProfile.DEVELOPMENT) applyEnabled(on);
    }

    private static void applyEnabled(boolean on) {
        if (on) {
            noticeEpoch++;
            disabledReason = "";
            noticeFailure = "";
            firstMismatch = "";
            dev.anneal.client.support.Notices.dismiss("visgraph-fast");
        }
        enabled = on;
    }

    public static double checkEvery() { return checkEvery; }

    public static void setCheckEvery(double v) { if (dev.anneal.BuildProfile.DEVELOPMENT) checkEvery = clampCheck(v); }

    public static boolean cacheEnabled() { return cacheEnabled; }

    public static void setCacheEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) cacheEnabled = on; }

    // ------------------------------------------------------------------ geometry

    /** Face bits in 26.3 {@code Direction} ordinal order: DOWN, UP, NORTH, SOUTH, WEST, EAST. */
    static final int F_DOWN = 1, F_UP = 2, F_NORTH = 4, F_SOUTH = 8, F_WEST = 16, F_EAST = 32;
    /** Every ordered face pair: {@code VisibilitySet} bit {@code a + 6 * b}. */
    static final long ALL = (1L << 36) - 1;
    /** For a face mask, the pairs vanilla's {@code VisibilitySet.add} sets (both orders and the diagonal). */
    static final long[] PAIRS = new long[64];
    /** The faces a cell lies on, by vanilla index {@code x | z << 4 | y << 8} (VisGraph.addEdges). */
    static final byte[] FACES = new byte[4096];
    /** Edge cells per BitSet word (word {@code y << 2 | z >> 2}, bit {@code x | (z & 3) << 4}). */
    static final long[] EDGE_WORD = new long[64];
    /** Per row {@code y << 4 | z}: the faces every cell of the row lies on (y and z), and its edge cells (x). */
    static final int[] ROW_FACES = new int[256], ROW_EDGE = new int[256];
    static final long X0 = 0x0001_0001_0001_0001L, X15 = 0x8000_8000_8000_8000L;
    private static final Direction[] DIRECTIONS = Direction.values();

    static {
        for (int m = 0; m < 64; m++) {
            long bits = 0;
            for (int a = 0; a < 6; a++) {
                if ((m & 1 << a) == 0) continue;
                for (int b = 0; b < 6; b++) if ((m & 1 << b) != 0) bits |= 1L << a + 6 * b;
            }
            PAIRS[m] = bits;
        }
        for (int i = 0; i < 4096; i++) {
            int x = i & 15, z = i >>> 4 & 15, y = i >>> 8;
            int f = (x == 0 ? F_WEST : x == 15 ? F_EAST : 0) | (y == 0 ? F_DOWN : y == 15 ? F_UP : 0) | (z == 0 ? F_NORTH : z == 15 ? F_SOUTH : 0);
            FACES[i] = (byte) f;
            if (f != 0) EDGE_WORD[i >>> 6] |= 1L << i;
        }
        for (int r = 0; r < 256; r++) {
            int y = r >>> 4, z = r & 15;
            ROW_FACES[r] = (y == 0 ? F_DOWN : y == 15 ? F_UP : 0) | (z == 0 ? F_NORTH : z == 15 ? F_SOUTH : 0);
            ROW_EDGE[r] = ROW_FACES[r] != 0 ? 0xFFFF : 0x8001;
        }
        if (DIRECTIONS.length != 6 || DIRECTIONS[0] != Direction.DOWN || DIRECTIONS[1] != Direction.UP || DIRECTIONS[2] != Direction.NORTH
            || DIRECTIONS[3] != Direction.SOUTH || DIRECTIONS[4] != Direction.WEST || DIRECTIONS[5] != Direction.EAST)
            throw new IllegalStateException("26.3 Direction order changed");
    }

    // ------------------------------------------------------------------ the floods (pure; no game state)

    /** Per-thread scratch: nothing is allocated per resolve beyond vanilla's result and the opaque words. */
    static final class Scratch {
        final long[] seen = new long[64];
        final int[] queue = new int[4096];
        final int[] rows = new int[256];
        /** Row flood stack: each push follows a visit that cleared at least one cell (at most four per visit). */
        final int[] stack = new int[4 * 4096 + 8];
        long resolves;
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    static Scratch scratch() { return SCRATCH.get(); }

    static final int AUTO = 0, CELLS = 1, ROWS = 2;
    /** Test hook: a deliberate defect for the contracts' mutation checks (0 = none; never set outside the contracts). */
    static int mutation = 0;
    static final int MUT_NO_DIAGONAL = 1, MUT_NO_EAST = 2, MUT_ROW_NO_Z_EDGE = 3, MUT_CELL_WRAP_X = 4, MUT_FIRST_COMPONENT_ONLY = 5,
        MUT_ROW_HALF_RUN = 6, MUT_CACHE_HASH_ONLY = 7, MUT_THRESHOLD = 8, MUT_CORRUPT_RESULT = 9;

    /**
     * The 36 visibility bits vanilla's resolve leaves for opaque words {@code words[0..n)} (bits past {@code n} are 0) and
     * vanilla's {@code empty} count: every pair for fewer than 256 opaque cells, none for a full section, else the flood.
     * {@code mode}: {@link #AUTO} (the heuristic), {@link #CELLS} or {@link #ROWS}.
     */
    static long pairs(long[] words, int n, int empty, Scratch s, int mode) {
        int opaque = 4096 - empty;
        if (mutation == MUT_THRESHOLD ? opaque <= 256 : opaque < 256) return ALL;
        if (empty == 0) return 0;
        boolean rows = mode == ROWS || mode == AUTO && pick(words, n);
        return rows ? floodRows(words, n, s) : floodCells(words, n, s);
    }

    /**
     * The heuristic: the row flood unless almost every open x-run is a single cell. It counts open cells and open runs (an
     * open cell whose -x neighbour is opaque or outside) with one shift per word; the row flood is picked when the average
     * run is at least 1.25 cells. Offline (efficiency cores, 13,000 bitmaps of every contract kind plus 1-wide shafts,
     * pockets and 1-cell lattices, bucketed by run length): below 1.25 cells the cell flood is faster (4.1 against 6.8 us:
     * a row visit costs about twice a cell visit and clears one cell), from 1.25 up the row flood is (5.9 against 6.7 us at
     * 1.25-1.5, 19.6 against 36.5 at 2-2.5, 7.3 against 46.0 at 8-12). Room grids are row-flood ground: their walls leave
     * runs of 2-6 cells and the rooms span many rows.
     */
    static boolean pick(long[] words, int n) {
        int open = 0, runs = 0;
        for (int w = 0; w < 64; w++) {
            long o = w < n ? ~words[w] : -1L;
            open += Long.bitCount(o);
            runs += Long.bitCount(o & ~(o << 1 & ~X0));
        }
        return 4 * open >= 5 * runs;
    }

    /** Cell flood: vanilla's breadth-first flood with a reused queue, a visited bitmap and a face mask. */
    static long floodCells(long[] words, int n, Scratch s) {
        long[] seen = s.seen;
        System.arraycopy(words, 0, seen, 0, n);
        for (int w = n; w < 64; w++) seen[w] = 0;
        int[] q = s.queue;
        boolean wrap = mutation == MUT_CELL_WRAP_X, firstOnly = mutation == MUT_FIRST_COMPONENT_ONLY;
        long pairs = 0;
        for (int w = 0; w < 64; w++) {
            long candidates;
            while ((candidates = ~seen[w] & EDGE_WORD[w]) != 0) {
                int start = w << 6 | Long.numberOfTrailingZeros(candidates);
                seen[w] |= 1L << start;
                q[0] = start;
                int head = 0, tail = 1, mask = 0;
                while (head < tail) {
                    int i = q[head++];
                    int f = FACES[i];
                    mask |= f;
                    int c;
                    long b;
                    if ((f & F_WEST) == 0 || wrap && i > 0) { c = i - 1; b = 1L << c; if ((seen[c >>> 6] & b) == 0) { seen[c >>> 6] |= b; q[tail++] = c; } }
                    if ((f & F_EAST) == 0 || wrap && i < 4095) { c = i + 1; b = 1L << c; if ((seen[c >>> 6] & b) == 0) { seen[c >>> 6] |= b; q[tail++] = c; } }
                    if ((f & F_NORTH) == 0) { c = i - 16; b = 1L << c; if ((seen[c >>> 6] & b) == 0) { seen[c >>> 6] |= b; q[tail++] = c; } }
                    if ((f & F_SOUTH) == 0) { c = i + 16; b = 1L << c; if ((seen[c >>> 6] & b) == 0) { seen[c >>> 6] |= b; q[tail++] = c; } }
                    if ((f & F_DOWN) == 0) { c = i - 256; b = 1L << c; if ((seen[c >>> 6] & b) == 0) { seen[c >>> 6] |= b; q[tail++] = c; } }
                    if ((f & F_UP) == 0) { c = i + 256; b = 1L << c; if ((seen[c >>> 6] & b) == 0) { seen[c >>> 6] |= b; q[tail++] = c; } }
                }
                pairs |= pairsOf(mask);
                if (pairs == ALL || firstOnly) return pairs;
            }
        }
        return pairs;
    }

    /** Row flood: rows of 16 cells as bit masks, grown from a stack, each visit closed to whole open runs. */
    static long floodRows(long[] words, int n, Scratch s) {
        int[] open = s.rows;
        for (int w = 0; w < 64; w++) {
            long o = w < n ? ~words[w] : -1L;
            int r = (w >>> 2) << 4 | (w & 3) << 2;   // row y << 4 | z of the word's first lane (z = (w & 3) * 4)
            open[r] = (int) o & 0xFFFF;
            open[r + 1] = (int) (o >>> 16) & 0xFFFF;
            open[r + 2] = (int) (o >>> 32) & 0xFFFF;
            open[r + 3] = (int) (o >>> 48);
        }
        int[] stack = s.stack;
        boolean noZEdge = mutation == MUT_ROW_NO_Z_EDGE, half = mutation == MUT_ROW_HALF_RUN, firstOnly = mutation == MUT_FIRST_COMPONENT_ONLY;
        long pairs = 0;
        for (int r = 0; r < 256; r++) {
            int candidates;
            while ((candidates = open[r] & ROW_EDGE[r]) != 0) {
                int sp = 0, mask = 0;
                stack[sp++] = r << 16 | candidates & -candidates;
                while (sp > 0) {
                    int item = stack[--sp];
                    int row = item >>> 16, o = open[row], seeds = item & o;
                    if (seeds == 0) continue;
                    int run = half ? fillEast(seeds, o) : fillRun(seeds, o);
                    open[row] = o & ~run;
                    mask |= (noZEdge ? ROW_FACES[row] & (F_DOWN | F_UP) : ROW_FACES[row]) | ((run & 1) != 0 ? F_WEST : 0) | ((run & 0x8000) != 0 ? F_EAST : 0);
                    int z = row & 15, t;
                    if (z != 0 && (t = run & open[row - 1]) != 0) stack[sp++] = row - 1 << 16 | t;
                    if (z != 15 && (t = run & open[row + 1]) != 0) stack[sp++] = row + 1 << 16 | t;
                    if (row >= 16 && (t = run & open[row - 16]) != 0) stack[sp++] = row - 16 << 16 | t;
                    if (row < 240 && (t = run & open[row + 16]) != 0) stack[sp++] = row + 16 << 16 | t;
                }
                pairs |= pairsOf(mask);
                if (pairs == ALL || firstOnly) return pairs;
            }
        }
        return pairs;
    }

    private static long pairsOf(int mask) {
        long p = PAIRS[mutation == MUT_NO_EAST ? mask & ~F_EAST : mask];
        if (mutation == MUT_NO_DIAGONAL) for (int a = 0; a < 6; a++) p &= ~(1L << a * 7);
        return p;
    }

    /** The open runs of row {@code o} (16 bits) that contain a seed: occluded fills toward +x, then -x. */
    static int fillRun(int seeds, int o) {
        int g = fillEast(seeds, o);
        int p = o;
        g |= p & g >>> 1;
        p &= p >>> 1;
        g |= p & g >>> 2;
        p &= p >>> 2;
        g |= p & g >>> 4;
        p &= p >>> 4;
        return g | p & g >>> 8;
    }

    static int fillEast(int g, int o) {
        int p = o;
        g |= p & g << 1;
        p &= p << 1;
        g |= p & g << 2;
        p &= p << 2;
        g |= p & g << 4;
        p &= p << 4;
        return g | p & g << 8;
    }

    // ------------------------------------------------------------------ result cache (exact: whole bitmaps)

    static final int SLOTS = 2048;
    private static final long[][] CACHE_WORDS = new long[SLOTS][64];
    private static final long[] CACHE_PAIRS = new long[SLOTS], CACHE_HASH = new long[SLOTS];
    private static final StampedLock[] CACHE_LOCKS = new StampedLock[SLOTS];

    static {
        for (int i = 0; i < SLOTS; i++) CACHE_LOCKS[i] = new StampedLock();
        java.util.Arrays.fill(CACHE_PAIRS, -1L);
    }

    static long hash(long[] words, int n) {
        long h = 0x9E3779B97F4A7C15L ^ n;
        for (int w = 0; w < n; w++) {
            h = (h ^ words[w]) * 0xBF58476D1CE4E5B9L;
            h ^= h >>> 31;
        }
        h *= 0x94D049BB133111EBL;
        return h ^ h >>> 29;
    }

    /** The cached pairs for exactly these words, or -1. */
    static long cached(long[] words, int n, long h) {
        int slot = (int) h & SLOTS - 1;
        StampedLock lock = CACHE_LOCKS[slot];
        long stamp = lock.tryOptimisticRead();
        if (stamp == 0) return -1;
        long p = CACHE_PAIRS[slot];
        if (p < 0 || CACHE_HASH[slot] != h) return -1;
        if (mutation != MUT_CACHE_HASH_ONLY) {
            long[] stored = CACHE_WORDS[slot];
            for (int w = 0; w < 64; w++) if (stored[w] != (w < n ? words[w] : 0)) return -1;
        }
        return lock.validate(stamp) ? p : -1;
    }

    static void store(long[] words, int n, long h, long p) {
        int slot = (int) h & SLOTS - 1;
        StampedLock lock = CACHE_LOCKS[slot];
        long stamp = lock.tryWriteLock();
        if (stamp == 0) return;   // another worker is writing this slot: leave it
        try {
            if (CACHE_PAIRS[slot] >= 0) cacheEvictions.increment();
            long[] stored = CACHE_WORDS[slot];
            System.arraycopy(words, 0, stored, 0, n);
            for (int w = n; w < 64; w++) stored[w] = 0;
            CACHE_HASH[slot] = h;
            CACHE_PAIRS[slot] = p;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** Contracts and level changes: forget every slot. */
    static void clearCache() {
        for (int i = 0; i < SLOTS; i++) {
            long stamp = CACHE_LOCKS[i].writeLock();
            try { CACHE_PAIRS[i] = -1; } finally { CACHE_LOCKS[i].unlockWrite(stamp); }
        }
    }

    // ------------------------------------------------------------------ the mixin entry

    static final LongAdder resolves = new LongAdder(), trivialAll = new LongAdder(), trivialNone = new LongAdder(), floodsRows = new LongAdder(),
        floodsCells = new LongAdder(), cacheHits = new LongAdder(), cacheMisses = new LongAdder(), cacheEvictions = new LongAdder(),
        fastNanos = new LongAdder(), checks = new LongAdder(), checkFastNanos = new LongAdder(), checkVanillaNanos = new LongAdder(),
        mismatches = new LongAdder(), errors = new LongAdder();

    /**
     * {@code VisGraph.resolve} with the feature on (VisGraphFastMixin; any compile thread). {@code opaque} and {@code empty}
     * are the graph's own fields; {@code vanilla} runs vanilla's resolve.
     */
    public static VisibilitySet resolve(BitSet opaque, int empty, Operation<VisibilitySet> vanilla) {
        resolves.increment();
        if (4096 - empty < 256) { trivialAll.increment(); return vanilla.call(); }
        if (empty == 0) { trivialNone.increment(); return vanilla.call(); }
        Scratch s = SCRATCH.get();
        long start = System.nanoTime();
        long[] words = opaque.toLongArray();
        int n = words.length;
        long p;
        try {
            p = compute(words, n, empty, s);
        } catch (RuntimeException e) {
            errors.increment();
            fail("threw " + e);
            return vanilla.call();
        }
        long fast = System.nanoTime() - start;
        fastNanos.add(fast);
        if (mutation == MUT_CORRUPT_RESULT) p ^= 1L << 13;
        int every = checkEvery;
        if (every > 0 && ++s.resolves % every == 0) {
            long t = System.nanoTime();
            VisibilitySet expected = vanilla.call();   // vanilla's flood consumes the bitmap: after ours
            checkVanillaNanos.add(System.nanoTime() - t);
            checkFastNanos.add(fast);
            checks.increment();
            long want = bits(expected);
            if (want != p) {
                mismatches.increment();
                fail(String.format(Locale.ROOT, "36-bit result %09x, vanilla %09x, opaque %d", p, want, 4096 - empty));
            }
            return expected;
        }
        return result(p);
    }

    /** Cache lookup, then the picked flood, then the cache store. */
    static long compute(long[] words, int n, int empty, Scratch s) {
        boolean useCache = cacheEnabled;
        long h = 0;
        if (useCache) {
            h = hash(words, n);
            long p = cached(words, n, h);
            if (p >= 0) { cacheHits.increment(); return p; }
            cacheMisses.increment();
        }
        boolean rows = pick(words, n);
        long p = rows ? floodRows(words, n, s) : floodCells(words, n, s);
        (rows ? floodsRows : floodsCells).increment();
        if (useCache) store(words, n, h, p);
        return p;
    }

    private static synchronized void fail(String what) {
        if (firstMismatch.isEmpty()) firstMismatch = what;
        if (enabled) {
            enabled = false;
            disabledReason = "self-check: " + what;
            long receipt = noticeEpoch;
            try { dev.anneal.client.support.Notices.warn("visgraph-fast", "Fast section visibility is off for this session", disabledReason); }
            catch (RuntimeException | LinkageError reporting) { if (receipt == noticeEpoch && !enabled) noticeFailure = reporting.toString(); }
            LOG.error("Anneal visgraph_fast: {}; visgraph_fast is off for this session", what);
        }
    }

    /** A VisibilitySet with exactly these pairs, through vanilla's own setter (symmetric pairs: one call per unordered pair). */
    static VisibilitySet result(long pairs) {
        VisibilitySet set = new VisibilitySet();
        for (int a = 0; a < 6; a++)
            for (int b = a; b < 6; b++)
                if ((pairs & 1L << a + 6 * b) != 0) set.set(DIRECTIONS[a], DIRECTIONS[b], true);
        return set;
    }

    /** The 36 pairs a VisibilitySet answers. */
    static long bits(VisibilitySet set) {
        long out = 0;
        for (int a = 0; a < 6; a++)
            for (int b = 0; b < 6; b++)
                if (set.visibilityBetween(DIRECTIONS[a], DIRECTIONS[b])) out |= 1L << a + 6 * b;
        return out;
    }

    // ------------------------------------------------------------------ diagnostics

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("check_every", checkEvery);
        o.addProperty("cache", cacheEnabled);
        long total = resolves.sum(), rows = floodsRows.sum(), cells = floodsCells.sum(), hits = cacheHits.sum();
        o.addProperty("resolves", total);
        o.addProperty("trivial_all_visible", trivialAll.sum());
        o.addProperty("trivial_none_visible", trivialNone.sum());
        o.addProperty("floods_rows", rows);
        o.addProperty("floods_cells", cells);
        o.addProperty("cache_hits", hits);
        o.addProperty("cache_misses", cacheMisses.sum());
        o.addProperty("cache_evictions", cacheEvictions.sum());
        long fast = rows + cells + hits;
        o.addProperty("fast_us_per_resolve", fast == 0 ? 0 : fastNanos.sum() / 1e3 / fast);
        long c = checks.sum();
        o.addProperty("checks", c);
        o.addProperty("check_fast_us", c == 0 ? 0 : checkFastNanos.sum() / 1e3 / c);
        o.addProperty("check_vanilla_us", c == 0 ? 0 : checkVanillaNanos.sum() / 1e3 / c);
        o.addProperty("mismatches", mismatches.sum());
        o.addProperty("errors", errors.sum());
        o.addProperty("first_mismatch", firstMismatch);
        o.addProperty("disabled_reason", disabledReason);
        o.addProperty("notice_failure", noticeFailure);
        var shares = new JsonArray();
        shares.add(rows);
        shares.add(cells);
        shares.add(hits);
        o.add("rows_cells_hits", shares);
        return o;
    }

    public static String summary() {
        long c = checks.sum();
        return String.format(Locale.ROOT, "visgraph_fast %s: %d resolves (rows %d, cells %d, cache hits %d), checks %d (fast %.1f us, vanilla %.1f us), mismatches %d%s",
            enabled ? "on" : "off", resolves.sum(), floodsRows.sum(), floodsCells.sum(), cacheHits.sum(), c,
            c == 0 ? 0 : checkFastNanos.sum() / 1e3 / c, c == 0 ? 0 : checkVanillaNanos.sum() / 1e3 / c, mismatches.sum(),
            disabledReason.isEmpty() ? "" : " (" + disabledReason + ")");
    }

    /** Contracts: forget counters, the cache, the mutation and the switch state. */
    static void resetForTests() {
        for (LongAdder a : new LongAdder[] {resolves, trivialAll, trivialNone, floodsRows, floodsCells, cacheHits, cacheMisses, cacheEvictions,
            fastNanos, checks, checkFastNanos, checkVanillaNanos, mismatches, errors}) a.reset();
        clearCache();
        mutation = 0;
        enabled = false;
        cacheEnabled = true;
        checkEvery = CHECK_PERIOD;
        disabledReason = "";
        firstMismatch = "";
        noticeFailure = "";
        noticeEpoch++;
        dev.anneal.client.support.Notices.dismiss("visgraph-fast");
        SCRATCH.get().resolves = 0;
    }
}
