package dev.anneal.client.metal;

import java.util.Set;

/**
 * Every key the backend reads from {@code anneal-metal-options.json} (including the flow and present
 * options its configure calls read). A one-launch overlay ({@code anneal-metal-options-once.json}) may only use these:
 * a misspelt key in a measured run must fail loudly, not silently do nothing. {@code tools/test_option_keys.py}
 * re-reads the sources and fails when this list falls behind.
 */
public final class MetalOptionKeys {
    public static final Set<String> KNOWN = Set.of(
            "sign_lines", "outline_memo",
            "async_submission", "be_filter", "buffer_renaming", "cache_clear_views",
            "compile_queue_nolock", "defer_fences", "dense_walk", "direct_arena_uploads", "direct_uploads",
            "elide_empty_passes", "encode_filter",
            "face_decisions", "face_skip", "face_skip_worker",
            "fast_terrain", "flat_prepare", "flat_translucent", "fold_clears", "gpu_indexed_icb",
            "gpu_keep_warm_auto",

            "incremental_sections",
            "incremental_verify",

            "light_sources_check", "light_sources_thread", "light_thread",
            "nametag_memo",
            "occlusion",

            "prepare_evict_groups", "prewarm_pipelines", "rgss_early_out",
            "screen_open_fixes",

            "terrain_draw_cache",
            "vertex_renaming",
            "transient_pool",
            "particle_fast", "particle_fast_check", "leak_watch", "leak_watch_minutes", "visgraph_fast", "visgraph_fast_check", "visgraph_fast_cache");

    private MetalOptionKeys() {}
}
