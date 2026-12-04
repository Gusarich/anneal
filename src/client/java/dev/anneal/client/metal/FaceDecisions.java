package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import com.mojang.renderpearl.api.buffers.GpuBuffer;

/**
 * Development-only face-skip decisions from one 64-byte row per section layer, next to
 * the flat record ({@link SectionTable}), arena layout only. Player builds keep this path off.
 *
 * <p>{@code FaceSkip.Frame.use} loads the face side array, the mesh (two lines) and its list (two to three lines) for
 * every SOLID/CUTOUT row. A row holds a conservative copy of the decision
 * {@code use()} would take for the mesh's current list: written whenever {@code current} changes or a record is filled,
 * never per frame. The flat path answers from the row when its epoch matches, the projection still satisfies the list's
 * bounds, and the section-local float eye lies inside the row's box; otherwise the row says UNKNOWN and {@code use()}
 * runs as before.
 *
 * <p>Exactness: the row's box lies inside the list's admissible region (radius box, open half-spaces and the inscribed
 * cube of the general-slack sphere), shrunk by 2^-12 block and rounded inward to float, which covers the float rounding
 * of the local eye for |coordinates| below 2048; projection bounds are rounded so the test is stricter than
 * {@link FaceSkipList#admits}; the near-plane guard uses the section cube [-1, 17]^3, which contains the mesh bounds
 * (checked at write). Every assignment of {@code current} re-syncs the row; a rotating slice of rows is rebuilt and
 * compared each frame, and a mismatch turns the feature off.
 */
public final class FaceDecisions {
    private FaceDecisions() {}

    static final int STRIDE = 16;
    static final int STATE = 0, COUNT = 1, FIRST = 2, EPOCH = 3, OMITTED = 4, LAST_USE = 5,
        FOCAL = 6, CORNER = 7, EPS = 8, LO_X = 9, HI_X = 10, LO_Y = 11, HI_Y = 12, LO_Z = 13, HI_Z = 14;
    static final int NONE = 0, LIST = 1, OMIT_ALL = 2, KEEP = 3, UNCLASSIFIED = 4;
    static final int UNKNOWN = Integer.MIN_VALUE;
    static final double SHRINK = 1.0 / 4096, LOCAL_LIMIT = 2048;

    static volatile boolean enabled = dev.anneal.BuildProfile.DEVELOPMENT;
    private static volatile String disabledReason = "", noticeFailure = "";
    private static long noticeEpoch;
    static long hits, unknown, rowsWritten, rowMismatches, checked, staleConservative;

    public static void configure(JsonObject json) { if (dev.anneal.BuildProfile.DEVELOPMENT) setEnabled(MetalBackend.flag(json, "face_decisions", true)); }
    public static boolean enabled() { return dev.anneal.BuildProfile.DEVELOPMENT && enabled; }
    public static synchronized void setEnabled(boolean on) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        if (on) {
            noticeEpoch++;
            disabledReason = "";
            noticeFailure = "";
            dev.anneal.client.support.Notices.dismiss("face-decisions");
        }
        enabled = on;
    }

    /** Row offset of (record index, layer). */
    static int row(int index, int layer) { return (index * 2 + layer) * STRIDE; }

    /**
     * Writes into {@code out[at..at+STRIDE)} the row for mesh {@code f} (or UNCLASSIFIED for null) at record origin
     * (ox, oy, oz); {@code lastUse} is kept as given. Pure: used by attach, sync and the per-frame check.
     */
    static void write(int[] out, int at, FaceSkipMesh f, int ox, int oy, int oz, long epoch, GpuBuffer arenaBuffer, int lastUse) {
        java.util.Arrays.fill(out, at, at + STRIDE, 0);
        out[at + LAST_USE] = lastUse;
        if (f == null) { out[at + STATE] = UNCLASSIFIED; return; }
        FaceSkipList l = f.current;
        if (l == null || l.epoch != epoch || l.originX != ox || l.originY != oy || l.originZ != oz) return;   // NONE
        int state;
        if (l.omitted == 0) state = KEEP;
        else {
            // The near-plane shortcut needs the mesh inside the section cube [-1, 17]^3.
            if (!(f.minX >= -1 && f.minY >= -1 && f.minZ >= -1 && f.maxX <= 17 && f.maxY <= 17 && f.maxZ <= 17)) return;
            if (l.indexCount == 0) state = OMIT_ALL;
            else {
                if (arenaBuffer == null || f.listBuffer != arenaBuffer || f.listOffset % 4 != 0 || f.listOffset / 4 > Integer.MAX_VALUE) return;
                state = LIST;
                out[at + COUNT] = l.indexCount;
                out[at + FIRST] = (int) (f.listOffset / 4);
                out[at + OMITTED] = l.omitted;
            }
        }
        double s = l.generalSlack == Double.POSITIVE_INFINITY ? Double.POSITIVE_INFINITY : l.generalSlack / Math.sqrt(3) * (1 - 1e-9);
        if (!box(out, at + LO_X, l.eyeX, l.radius, l.loX, l.hiX, s, ox)
            || !box(out, at + LO_Y, l.eyeY, l.radius, l.loY, l.hiY, s, oy)
            || !box(out, at + LO_Z, l.eyeZ, l.radius, l.loZ, l.hiZ, s, oz)) {
            java.util.Arrays.fill(out, at, at + STRIDE, 0);
            out[at + LAST_USE] = lastUse;
            return;   // NONE
        }
        out[at + FOCAL] = Float.floatToRawIntBits(roundUp(l.focal));
        out[at + CORNER] = Float.floatToRawIntBits(roundDown(l.cornerTangent));
        out[at + EPS] = Float.floatToRawIntBits(roundDown(l.epsilonPx));
        out[at + EPOCH] = (int) l.epoch;
        out[at + STATE] = state;
    }

    /** One axis of the row box (local, float, inward); false when empty or too far from the origin. */
    private static boolean box(int[] out, int at, double eye, double radius, double lo, double hi, double slack, int origin) {
        double a = Math.max(Math.max(eye - radius, lo), eye - slack) - origin + SHRINK;
        double b = Math.min(Math.min(eye + radius, hi), eye + slack) - origin - SHRINK;
        if (!(a <= b) || !(Math.abs(a) < LOCAL_LIMIT) || !(Math.abs(b) < LOCAL_LIMIT)) return false;
        float af = (float) a; if (af < a) af = Math.nextUp(af);
        float bf = (float) b; if (bf > b) bf = Math.nextDown(bf);
        if (!(af <= bf)) return false;
        out[at] = Float.floatToRawIntBits(af);
        out[at + 1] = Float.floatToRawIntBits(bf);
        return true;
    }

    static float roundUp(double v) { float f = (float) v; return f < v ? Math.nextUp(f) : f; }
    static float roundDown(double v) { float f = (float) v; return f > v ? Math.nextDown(f) : f; }

    /** SectionTable.fill: record {@code index}'s layer gets mesh {@code f} (or none); attach and write its row. */
    static void attach(int[] d, int index, int layer, FaceSkipMesh f, int ox, int oy, int oz) {
        int at = row(index, layer);
        if (d == null || at + STRIDE > d.length) return;
        if (f != null) f.decisionRow = index * 2 + layer;
        write(d, at, f, ox, oy, oz, FaceSkip.epoch(), FaceSkip.arenaBuffer(), f == null ? 0 : (int) f.lastUse);
        rowsWritten++;
    }

    /** {@code f.current} changed: rewrite f's row if f still owns it (the record's origin, the stamp kept). */
    static void sync(FaceSkipMesh f) {
        if (f == null || f.decisionRow < 0) return;
        int[] d = SectionTable.decisions(); FaceSkipMesh[] faces = SectionTable.faces(); int[] t = SectionTable.table();
        int r = f.decisionRow, at = r * STRIDE, rec = (r / 2) * SectionTable.STRIDE;
        if (d == null || faces == null || r >= faces.length || faces[r] != f || at + STRIDE > d.length || rec + SectionTable.STRIDE > t.length) return;
        write(d, at, f, t[rec + SectionTable.OX], t[rec + SectionTable.OY], t[rec + SectionTable.OZ], FaceSkip.epoch(), FaceSkip.arenaBuffer(), d[at + LAST_USE]);
        rowsWritten++;
    }

    /** The last face-skip frame a row admitted {@code f}, or Long.MIN_VALUE. */
    static long lastUse(FaceSkipMesh f) {
        if (f == null || f.decisionRow < 0) return Long.MIN_VALUE;
        int[] d = SectionTable.decisions(); FaceSkipMesh[] faces = SectionTable.faces();
        int r = f.decisionRow, at = r * STRIDE;
        if (d == null || faces == null || r >= faces.length || faces[r] != f || at + STRIDE > d.length) return Long.MIN_VALUE;
        return d[at + LAST_USE];
    }

    private static final int[] scratch = new int[STRIDE];

    /**
     * The mandatory per-frame check for one record (its two rows): rebuild each row from its mesh with the same writer and
     * compare all slots. Rows of an older face-skip epoch are skipped (decide never answers from them). A mismatch turns
     * face decisions off for the session.
     */
    static boolean verifyRecord(int[] d, int[] t, FaceSkipMesh[] faces, int index) {
        int rec = index * SectionTable.STRIDE;
        if (d == null || faces == null || rec + SectionTable.STRIDE > t.length) return true;
        int epoch = (int) FaceSkip.epoch();
        for (int layer = 0; layer < 2; layer++) {
            int at = row(index, layer);
            if (at + STRIDE > d.length || index * 2 + layer >= faces.length) continue;
            int state = d[at + STATE];
            // Only decisive rows from this epoch can omit geometry. An unfilled or unclassified row
            // uses the original draw, so it is safe to leave that row unchecked until it is filled.
            if (state != LIST && state != OMIT_ALL && state != KEEP) { staleConservative++; continue; }
            if (d[at + EPOCH] != epoch) continue;
            FaceSkipMesh f = faces[index * 2 + layer];
            write(scratch, 0, f, t[rec + SectionTable.OX], t[rec + SectionTable.OY], t[rec + SectionTable.OZ], FaceSkip.epoch(), FaceSkip.arenaBuffer(), d[at + LAST_USE]);
            checked++;
            for (int i = 0; i < STRIDE; i++) if (scratch[i] != d[at + i]) {
                rowMismatches++;
                failRecord(index, layer, i, d[at + i], scratch[i], state, scratch[STATE]);
                return false;
            }
        }
        return true;
    }

    private static synchronized void failRecord(int index, int layer, int slot, int stored, int expected, int state, int expectedState) {
        if (!enabled) return;
        enabled = false;
        disabledReason = "record " + index + " layer " + layer + " slot " + slot + ": stored " + stored + ", mesh gives " + expected;
        long receipt = noticeEpoch;
        try { dev.anneal.client.support.Notices.warn("face-decisions", "Face decisions are off for this session", disabledReason); }
        catch (RuntimeException | LinkageError reporting) { if (receipt == noticeEpoch && !enabled) noticeFailure = reporting.toString(); }
        dev.anneal.client.AnnealClient.LOGGER.error("Anneal face_decisions: row of record {} layer {} differs from its mesh (slot {}: stored {}, mesh gives {}; states {} vs {}); off for this session",
            index, layer, slot, stored, expected, state, expectedState);
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("disabled_reason", disabledReason);
        o.addProperty("notice_failure", noticeFailure);
        o.addProperty("hits", hits);
        o.addProperty("unknown", unknown);
        o.addProperty("rows_written", rowsWritten);
        o.addProperty("rows_checked", checked);
        o.addProperty("row_mismatches", rowMismatches);
        o.addProperty("rows_conservative_skipped", staleConservative);
        return o;
    }

    public static String summary() { return "rows decided " + hits + ", unknown " + unknown + ", mismatches " + rowMismatches; }
}
