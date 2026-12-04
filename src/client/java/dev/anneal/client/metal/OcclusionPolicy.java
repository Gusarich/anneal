package dev.anneal.client.metal;

import java.util.Locale;

/** Exact legacy rule for deciding whether occlusion work pays; skipping only culls less. */
public final class OcclusionPolicy {
    public static final double MIN_HIDDEN_PCT = 1;
    static final int LEGACY_LOW_FRAMES = 16, LEGACY_PROBE_EVERY = 8;
    private int lowYield, sinceProbe;
    private long decisions, encoded, skipped;

    public boolean encode(long tested, long hidden, long occluders) {
        decisions++;
        if (tested > 0) {
            // Back off when the hidden geometry does not cover the extra occluder work.
            double pct = MIN_HIDDEN_PCT;
            boolean pays = 100.0 * hidden >= pct * tested && hidden >= occluders;
            boolean clearlyPays = 100.0 * hidden >= 2 * pct * tested && 2 * hidden >= 3 * occluders;
            if (!pays) lowYield = Math.min(lowYield + 1, 1 << 20);
            else if (clearlyPays) lowYield = 0;
        }
        if (lowYield >= LEGACY_LOW_FRAMES && (++sinceProbe & (LEGACY_PROBE_EVERY - 1)) != 0) {
            skipped++;
            return false;
        }
        if (lowYield < LEGACY_LOW_FRAMES) sinceProbe = 0;
        encoded++;
        return true;
    }

    public long decisions() { return decisions; }
    public long encodedFrames() { return encoded; }
    public long skippedFrames() { return skipped; }

    public String describe() {
        return String.format(Locale.ROOT, "legacy (pays at >= %.0f%% hidden and the occluder quads; every 8th frame after 16 that do not)", MIN_HIDDEN_PCT);
    }
}
