package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.IndexType;
import dev.anneal.client.metal.FastTerrainPreparer.Group;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * The draw groups {@link FastTerrainPreparer} keeps between frames: one per (vertex buffer, index buffer, index type,
 * layer) identity, found by identity ({@link #lookup}) or by the id its flat records store ({@link #byId}).
 *
 * <p>The registry retains buffers until their heaps close. Each dead group is removed separately
 * by {@link #sweep}, every {@link #SWEEP_FRAMES} frames, to keep live section records valid:
 * <ul>
 * <li>A group whose buffer is closed is evicted. Nothing live can use it: a heap closes only after every allocation in
 *   it was freed, and a mesh's allocation is freed after its section switched to a newer mesh, which made the section's
 *   record stale by version. So no current record or per-mesh cache entry names a closed buffer.
 * <li>Ids are never reused. The evicted id keeps a {@link #DEAD} slot, so a record that did outlive its heap would find
 *   a closed group (the preparer then declines the frame and turns the table off) instead of a different buffer.
 * <li>A group nobody drew from for {@code idleFrames} frames releases the row arrays a busy frame grew, keeping its
 *   identity. Evicting a live buffer's group would make its section records stale.
 * <li>Only when the ids reach {@code maxIds} (dead slots pile up) does everything restart: ids from 0 and a new
 *   {@link #epoch}.
 * </ul>
 * Live groups are one per live buffer, so memory is bounded by the heaps vanilla keeps open.
 */
final class TerrainGroups {
    /** Hash of a group's identity (vanilla's grouping key); tests replace it to force collisions. */
    interface Key{int of(GpuBuffer vertices,GpuBuffer indices,ChunkSectionLayer layer);}
    static final Key IDENTITY=(v,i,layer)->31*(31*System.identityHashCode(v)+System.identityHashCode(i))+layer.ordinal();
    /** Frames between sweeps: dead groups cost a few KB until then, and a sweep reads every id once. */
    static final int SWEEP_FRAMES=64;
    /** Prepared frames without a draw before a group trims its arrays: about 17 s at 240 FPS, so a camera that looks away
     * and back does not make a big group regrow its rows (one copy per doubling) every few seconds. */
    static final int IDLE_FRAMES=4096;
    /** Twice the frame limit of {@link TerrainGroupAudit#MAX_GROUPS}: more ids than that mean mostly dead ones. */
    static final int MAX_IDS=2*TerrainGroupAudit.MAX_GROUPS;
    /** Slot of an evicted group. Closed by construction ({@link Group#closed}), never active. */
    static final Group DEAD=new Group(null,null,null,null);
    /** Lifetime counts over every registry, for diagnostics. */
    static long evicted,trimmed,restarts;
    private static int liveNow,idsNow;

    private final Int2ObjectOpenHashMap<Group> cache=new Int2ObjectOpenHashMap<>();
    private final ArrayList<Group> byId=new ArrayList<>();
    private final Key key;
    private final int idleFrames,maxIds;
    private int dead;
    /** Moves on whenever the ids restart: records and per-mesh group references stamped earlier are stale. */
    long epoch;

    TerrainGroups(){this(IDENTITY,IDLE_FRAMES,MAX_IDS);}
    TerrainGroups(Key key,int idleFrames,int maxIds){this.key=key;this.idleFrames=idleFrames;this.maxIds=maxIds;}

    Group lookup(GpuBuffer v,GpuBuffer i,IndexType t,ChunkSectionLayer layer){
        int k=key.of(v,i,layer);
        Group head=cache.get(k),g=head;
        while(g!=null&&!g.matches(v,i,t,layer))g=g.next;
        if(g==null){g=new Group(v,i,t,layer);g.next=head;cache.put(k,g);g.id=byId.size();byId.add(g);}
        return g;
    }

    /** The group a flat record names ({@link #DEAD} if it was evicted). */
    Group byId(int id){return byId.get(id);}
    /** Ids handed out since the last restart, dead ones included. */
    int size(){return byId.size();}
    int live(){return byId.size()-dead;}

    /** The mesh's group for its layer {@code li}, resolved once per epoch (a restart makes the reference stale). */
    Group cached(TerrainDrawCache dc,int li,ChunkSectionLayer layer){
        if(dc.groupEpoch!=epoch){Arrays.fill(dc.group,null);dc.groupEpoch=epoch;}
        Group g=dc.group[li];
        if(g==null){g=lookup(dc.vertices[li],null,null,layer);dc.group[li]=g;}
        return g;
    }

    /** Frame start (before any group is used), every {@link #SWEEP_FRAMES}: evicts closed groups, trims idle ones. */
    void sweep(long generation){
        for(int id=0;id<byId.size();id++){
            Group g=byId.get(id);
            if(g==DEAD)continue;
            if(g.closed())evict(g);
            else if(generation-g.generation>idleFrames&&g.trim())trimmed++;
        }
        liveNow=live();idsNow=size();
        if(byId.size()>=maxIds)clear();
    }

    private void evict(Group g){
        int k=key.of(g.vertices,g.indices,g.layer);
        Group head=cache.get(k);
        if(head==g){if(g.next==null)cache.remove(k);else cache.put(k,g.next);}
        else for(Group p=head;p!=null;p=p.next)if(p.next==g){p.next=g.next;break;}
        g.next=null;
        byId.set(g.id,DEAD);dead++;evicted++;
    }

    /** Every group goes and the ids restart: the old periodic reset (prepare_evict_groups off), and the way out when the
     * ids run out. Records and per-mesh references from before are stale. */
    void clear(){
        cache.clear();byId.clear();dead=0;epoch++;restarts++;
    }

    /** leak_watch gauge (any thread, a racy int read; MetalMetrics.terrainLiveGroups): groups alive at the last sweep. */
    static long liveGroups(){return liveNow;}

    static JsonObject diagnostics(){
        var o=new JsonObject();
        o.addProperty("evicted_closed",evicted);
        o.addProperty("trimmed_idle",trimmed);
        o.addProperty("id_restarts",restarts);
        o.addProperty("live_groups_at_last_sweep",liveNow);
        o.addProperty("ids_at_last_sweep",idsNow);
        o.addProperty("scope","Lifetime counts over every preparer: groups dropped because their buffer closed, idle groups that released "
            +"their row arrays, restarts of the id space (every flat record stale: the old 512-frame reset counts here too).");
        return o;
    }
}
