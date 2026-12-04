package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * Flat per-section draw records for the development {@link FastTerrainPreparer} path.
 *
 * <p>A section without translucent geometry has one 64-byte record, indexed by its fixed
 * {@code RenderSection.index}.
 * The record holds its origin and its SOLID and CUTOUT draws: count, base vertex and the preparer's group.
 * A frame reads the section object (for its index and fade-in) and that one line.
 *
 * <p>Exactness: a record is a copy of the section's TerrainDrawCache entries for its current mesh,
 * which are fixed for the mesh's lifetime. Meshes change only in {@code setSectionMesh}, {@code reset}
 * and the occlusion graph's UNCOMPILED-to-EMPTY swap. Mixins bump the record's version after each of
 * them, on whatever thread they run. A record stores the version it read before reading the mesh, so a
 * swap during a fill leaves the record stale and unused. Records are discarded when the preparer's
 * group ids restart (epoch: {@link TerrainGroups}, only when its ids run out, or every 512th frame with
 * prepare_evict_groups off) and when the view area is recreated. A group whose buffer closes costs no
 * record: the records that named it were stale already, by version. Every 256th prepared frame, each
 * record in use is re-checked against the live mesh. A mismatch logs and turns the table off for
 * the session.
 *
 * <p>With face skipping a side array holds each record's SOLID and CUTOUT face_skip
 * classifications ({@link FaceSkip#eligible}), written by the same fill before the record is stamped. A mesh's
 * classifications are fixed at its construction, so they are as current as the record: the flat path takes the same
 * face decision as the cached path from them.
 */
public final class SectionTable {
    static final int STRIDE = 16, VERSION = 0, STAMP = 1, EPOCH = 2, FLAGS = 3, OX = 4, OY = 5, OZ = 6;
    /** Per layer (SOLID = 0, CUTOUT = 1): count, base vertex, group id at {@code LAYER0 + 3 * layer}. */
    static final int LAYER0 = 7;
    static final int TRANSLUCENT = 1;
    /** flat_translucent: the record carries a translucent row ({@link #tdata}); the mesh has no draw at all. */
    static final int HAS_T = 2, EMPTY = 4;
    /** {@link #tdata} slots per record. */
    static final int T_STRIDE = 4, T_COUNT = 0, T_FIRST = 1, T_BASE = 2, T_GROUP = 3;
    /** Translucent rows of HAS_T records (render thread). */
    private static volatile int[] tdata = new int[0];
    private static volatile boolean flatTranslucent = true;
    static long translucentHits, emptyHits, translucentFills, emptyFills;
    private static final java.util.concurrent.atomic.AtomicLong indexUploadInvalidations = new java.util.concurrent.atomic.AtomicLong();
    private static final VarHandle INTS = MethodHandles.arrayElementVarHandle(int[].class);
    private static volatile int[] table = new int[0];
    /** Per record, the SOLID then CUTOUT classification (or null); no side array while face skipping is off. */
    private static volatile FaceSkipMesh[] faces;
    /** face_decisions rows (arena layout): 2 x FaceDecisions.STRIDE ints per record (render thread). */
    private static volatile int[] decisions;
    private static volatile boolean enabled = dev.anneal.BuildProfile.DEVELOPMENT;
    private static volatile String disabledReason;
    private static volatile String noticeFailure="";
    static long hits, fills, verified;
    /** Ended invalidations (after the version bump). */
    private static final java.util.concurrent.atomic.AtomicLong invalidations = new java.util.concurrent.atomic.AtomicLong();

    private SectionTable() {}

    public static boolean flatTranslucent() { return dev.anneal.BuildProfile.DEVELOPMENT && flatTranslucent; }
    public static void setFlatTranslucent(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) flatTranslucent = on; }
    static int[] tdata() { return tdata; }
    /** Whether {@code td} covers every record of {@code t}. */
    static boolean coversT(int[] td, int[] t) { return td != null && td.length >= t.length / STRIDE * T_STRIDE; }

    /** A translucent index buffer was re-uploaded for the section's current mesh (re-sort): its first index moved. */
    public static void indexUploaded(int index) {
        invalidate(index);
        indexUploadInvalidations.incrementAndGet();
    }

    public static void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        enabled = !json.has("flat_prepare") || json.get("flat_prepare").getAsBoolean();
        flatTranslucent = MetalBackend.flag(json, "flat_translucent", true);
    }

    public static boolean enabled() { return dev.anneal.BuildProfile.DEVELOPMENT && enabled && disabledReason == null; }

    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) enabled = on; }

    /** A view area was created (render thread): records for the old sections are gone. */
    public static void reset(int sections) {
        int count = Math.max(0, sections);
        faces = FaceSkip.enabled() ? new FaceSkipMesh[count * 2] : null;
        decisions = FaceSkip.enabled() ? new int[count * 2 * FaceDecisions.STRIDE] : null;
        table = new int[count * STRIDE];
        tdata = new int[count * T_STRIDE];
    }

    /** The face_skip side array (arena layout), read with {@link #table()}; null otherwise. */
    static FaceSkipMesh[] faces() { return faces; }

    /** The face_decisions rows ({@link FaceDecisions}), arena layout only; null otherwise. */
    static int[] decisions() { return decisions; }

    /** CPU contracts: install face-skip side arrays for a table of {@code sections} records. */
    static void installForTest(int sections, boolean faceArrays) {
        table = new int[sections * STRIDE];
        tdata = new int[sections * T_STRIDE];
        faces = faceArrays ? new FaceSkipMesh[sections * 2] : null;
        decisions = faceArrays ? new int[sections * 2 * FaceDecisions.STRIDE] : null;
    }

    /** Whether {@code faces} covers every record of {@code t}. */
    static boolean covers(FaceSkipMesh[] faces, int[] t) { return faces != null && faces.length >= t.length / STRIDE * 2; }

    /** The classification stored with record {@code index} for {@code layer} (SOLID = 0, CUTOUT = 1). */
    static FaceSkipMesh face(FaceSkipMesh[] faces, int index, int layer) { return faces[index * 2 + layer]; }

    /** After a section's mesh changed (any thread). */
    public static void invalidate(int index) {
        int[] t = table;
        int at = index * STRIDE + VERSION;
        if (index >= 0 && at < t.length) {
            INTS.getAndAdd(t, at, 1);
            invalidations.incrementAndGet();
        }
    }

    static int[] table() { return table; }

    /** Version to stamp a fill with; read before the section's mesh. */
    static int version(int[] t, int index) {
        int at = index * STRIDE;
        return at + STRIDE <= t.length ? (int) INTS.getVolatile(t, at + VERSION) : -1;
    }

    /** Whether a record names any opaque or translucent draw. The mesh verification checks this before using it. */
    static boolean renderable(int[] t, int at) {
        if ((t[at + LAYER0] | t[at + LAYER0 + 3]) != 0) return true;
        if ((t[at + FLAGS] & HAS_T) == 0) return false;
        int[] td = tdata; int k = at / STRIDE * T_STRIDE + T_COUNT;
        return k < td.length && td[k] != 0;
    }

    /** Record offset if the record is current for {@code epoch} and has no translucent draw, else -1. */
    static int lookup(int[] t, int index, int epoch) {
        int at = index * STRIDE;
        if (index < 0 || at + STRIDE > t.length) return -1;
        if (t[at + STAMP] != (int) INTS.getVolatile(t, at + VERSION) + 1) return -1;
        if (t[at + EPOCH] != epoch) return -1;
        int flags = t[at + FLAGS];
        if ((flags & TRANSLUCENT) != 0) return -1;
        if ((flags & (HAS_T | EMPTY)) != 0 && !flatTranslucent) return -1;
        return at;
    }

    /** Render thread, after the cached path handled a section (its SOLID and CUTOUT records are final). */
    static void fill(int[] t, int index, int version, int epoch, int ox, int oy, int oz, int n0, int b0, int g0, int n1, int b1, int g1) {
        fill(t, null, index, version, epoch, ox, oy, oz, n0, b0, g0, n1, b1, g1, null, null);
    }

    /** As above; with a side array ({@link #faces()}) also stores the two face_skip classifications, before the stamp. */
    static void fill(int[] t, FaceSkipMesh[] faces, int index, int version, int epoch, int ox, int oy, int oz,
                     int n0, int b0, int g0, int n1, int b1, int g1, FaceSkipMesh f0, FaceSkipMesh f1) {
        fill(t, faces, index, version, epoch, ox, oy, oz, n0, b0, g0, n1, b1, g1, f0, f1, 0, 0, 0, 0, -1);
    }

    /**
     * flat_translucent: as above, with record flags ({@link #HAS_T} with the translucent row, or {@link #EMPTY}); the
     * translucent row goes to {@link #tdata} before the stamp.
     */
    static void fill(int[] t, FaceSkipMesh[] faces, int index, int version, int epoch, int ox, int oy, int oz,
                     int n0, int b0, int g0, int n1, int b1, int g1, FaceSkipMesh f0, FaceSkipMesh f1,
                     int flags, int tCount, int tFirst, int tBase, int tGroup) {
        int at = index * STRIDE;
        if (version < 0 || at + STRIDE > t.length) return;
        if ((flags & HAS_T) != 0) {
            int[] td = tdata; int k = index * T_STRIDE;
            if (k + T_STRIDE > td.length) return;
            td[k + T_COUNT] = tCount; td[k + T_FIRST] = tFirst; td[k + T_BASE] = tBase; td[k + T_GROUP] = tGroup;
            translucentFills++;
        }
        if ((flags & EMPTY) != 0) emptyFills++;
        if (faces != null) {
            if (index * 2 + 1 >= faces.length) return;
            faces[index * 2] = f0;
            faces[index * 2 + 1] = f1;
            int[] d = decisions;
            if (d != null && faces == SectionTable.faces) {
                FaceDecisions.attach(d, index, 0, f0, ox, oy, oz);
                FaceDecisions.attach(d, index, 1, f1, ox, oy, oz);
            }
        }
        t[at + EPOCH] = epoch;
        t[at + FLAGS] = flags;
        t[at + OX] = ox;
        t[at + OY] = oy;
        t[at + OZ] = oz;
        t[at + LAYER0] = n0;
        t[at + LAYER0 + 1] = b0;
        t[at + LAYER0 + 2] = g0;
        t[at + LAYER0 + 3] = n1;
        t[at + LAYER0 + 4] = b1;
        t[at + LAYER0 + 5] = g1;
        t[at + STAMP] = version + 1;
        fills++;
    }

    static synchronized void disable(String reason) {
        if (disabledReason != null) return;
        disabledReason = reason;
        try { dev.anneal.client.support.Notices.warn("flat-prepare", "Flat terrain records are off for this session",
                "The normal terrain preparation path is in use. " + reason); }
        catch (RuntimeException | LinkageError reporting) { noticeFailure = reporting.toString(); }
        try { dev.anneal.client.AnnealClient.LOGGER.error("Anneal flat terrain records disabled for this session: {}", reason); }
        catch (RuntimeException | LinkageError ignored) {}
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("requested", enabled);
        o.addProperty("enabled", enabled());
        o.addProperty("notice_failure", noticeFailure);
        o.addProperty("active", enabled());
        if (disabledReason != null) o.addProperty("disabled_reason", disabledReason);
        o.addProperty("sections", table.length / STRIDE);
        o.addProperty("face_skip_side_array", faces != null);
        o.addProperty("hits", hits);
        o.addProperty("fills", fills);
        o.addProperty("invalidations", invalidations.get());
        o.addProperty("verified", verified);
        o.addProperty("flat_translucent", flatTranslucent());
        o.addProperty("translucent_hits", translucentHits);
        o.addProperty("empty_hits", emptyHits);
        o.addProperty("translucent_fills", translucentFills);
        o.addProperty("empty_fills", emptyFills);
        o.addProperty("index_upload_invalidations", indexUploadInvalidations.get());
        return o;
    }
}
