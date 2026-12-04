package dev.anneal.client.play;

/**
 * Per-frame wall-clock stage accumulators for the gameplay recorder.
 *
 * <p>Indices 0 to 5 mirror {@code StageProfiler}, which forwards its scopes here. Scopes nest
 * (for example {@code entity_extract} lies inside {@code level_extract} inside {@code extract}),
 * so stage times must not be summed. Only the render thread records; calls from any other
 * thread are ignored.
 */
public final class PlayStages {
    public static final int EXTRACT=0,DRAW=1,PREPARE=2,COMPILE=3,UPLOAD=4,LIMITER=5,
        EVENTS=6,PACKETS=7,TASKS=8,TEXTURES=9,TICK=10,SOUND=11,ACQUIRE=12,
        LEVEL_EXTRACT=13,REGION_COPY=14,ENTITY_EXTRACT=15,BLOCK_ENTITY_EXTRACT=16,PARTICLE_EXTRACT=17,
        GUI_EXTRACT=18,PENDING_TASKS=19,LEVEL_RENDER=20,SUBMIT_FEATURES=21,FRAME_GRAPH=22,
        SYNC_COMPILE=23,OCCLUSION=24,GUI_RENDER=25,BLIT=26,SUBMIT=27,PRESENT=28,LIGHT_UPDATE=29,GRID=30,EVENTS_OS=31,PREPARE_FEATURES=32,COUNT=33;
    public static final String[] NAMES={
        "extract","draw","prepare","compile","upload","limiter",
        "events","packets","tasks","textures","tick","sound","acquire",
        "level_extract","region_copy","entity_extract","block_entity_extract","particle_extract",
        "gui_extract","pending_tasks","level_render","submit_features","frame_graph",
        "sync_compile","occlusion","gui_render","blit","submit","present","light_update","grid",
        "events_os","prepare_features"};
    public static final int TICKS=0,SYNC_COMPILES=1,ASYNC_COMPILES=2,REGION_COPIES=3,MOUSE_EVENTS=4,MOUSE_TRAVEL=5,
        OCC_OCCLUDER_QUADS=6,OCC_TESTED_QUADS=7,OCC_CULLED_QUADS=8,OCC_CULLED_DRAWS=9,
        GRID_MOVES=13,GRID_CELLS=14,GRID_FULL=15,EVENT_COUNT=16,KEY_EVENTS=17,COUNTERS=19;
    // Counter slots 10 to 12 and 18 stay zero to preserve the recorder column layout.
    /** mouse_events: SDL mouse-motion events polled for this frame; mouse_travel_x16: their |dx|+|dy| in 1/16 counts.
     * occ_*: the most recently completed GPU frame's occlusion counts (OcclusionCulling), usually one or two frames old:
     * quads drawn into the occluder depth pass, SOLID/CUTOUT quads tested, and quads/draws found hidden (culled only in cull mode).
     * light_update (stage): ClientLevel.update, vanilla's per-frame client light poll and propagation.
     * grid (stage): camera moves of the section grids (RotatingSectionStorage.repositionCenter, both grids); grid_moves / grid_cells:
     * incremental moves and the cells they visited (SectionGrid); grid_full: vanilla full passes.
     * events_os (stage): time inside SDL_PollEvent, nested in events; event_count / key_events: events polled this frame;
     * prepare_features (stage): the level's FeatureRenderDispatcher.prepareFrame (entity, item and text vertex building),
     * inside level_render. frame_graph covers the level frame graph's execution. */
    public static final String[] COUNTER_NAMES={"ticks","sync_compiles","async_compiles","region_copies","mouse_events","mouse_travel_x16",
        "occ_occluder_quads","occ_tested_quads","occ_culled_quads","occ_culled_draws",
        "packets_left","light_tasks_left","sections_deferred","grid_moves","grid_cells","grid_full",
        "event_count","key_events","packet_max_us"};

    static boolean on;
    static Thread thread;
    private static final long[] starts=new long[COUNT],times=new long[COUNT];
    private static final int[] counts=new int[COUNTERS];

    private PlayStages(){}

    public static void begin(int stage){
        if(on&&Thread.currentThread()==thread)starts[stage]=System.nanoTime();
    }

    public static void end(int stage){
        if(on&&Thread.currentThread()==thread){
            long start=starts[stage];
            if(start!=0){times[stage]+=System.nanoTime()-start;starts[stage]=0;}
        }
    }

    public static void count(int counter){
        if(on&&Thread.currentThread()==thread)counts[counter]++;
    }

    public static void add(int counter,int value){
        if(on&&Thread.currentThread()==thread)counts[counter]+=value;
    }

    /** Keeps the frame's largest value (for example the slowest single packet). */
    public static void max(int counter,int value){
        if(on&&Thread.currentThread()==thread&&value>counts[counter])counts[counter]=value;
    }

    /** Copies counters then stage times into {@code out} at {@code offset} and clears them. */
    static void drainInto(long[] out,int offset){
        for(int i=0;i<COUNTERS;i++){out[offset+i]=counts[i];counts[i]=0;}
        offset+=COUNTERS;
        for(int i=0;i<COUNT;i++){out[offset+i]=times[i];times[i]=0;}
    }
}
