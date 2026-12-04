package dev.anneal.client.flow;

/** Extraction identity for render-thread caches. */
public final class FrameEpoch {
    /** Level extractions so far, so per-frame caches know when a new frame began. */
    public static long extractions;
    private FrameEpoch() {}
}
