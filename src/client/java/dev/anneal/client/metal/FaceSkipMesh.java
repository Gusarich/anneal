package dev.anneal.client.metal;

import org.lwjgl.system.MemoryUtil;

/** Immutable back-face classification of one compiled SOLID or CUTOUT section layer, plus the
 * render-thread state of its cached order-preserving index list.
 *
 * <p>Every quad keeps its original position {@code q}; a list only ever omits quads. Kinds:
 * an axis kind means all four vertices share one coordinate bit-exactly and both rasterized
 * triangles {@code (v0,v1,v2)} and {@code (v2,v3,v0)} wind toward the same axis direction;
 * {@link FaceSkipGeometry#GENERAL} stores both triangle planes; {@link FaceSkipGeometry#NEVER}
 * (degenerate, bow-tie, very thin or tiny) is never omitted. */
public final class FaceSkipMesh {
    final int quads;
    /** kind | shapeClass<<3, see {@link FaceSkipGeometry}. */
    final byte[] kind;
    /** Axis kinds: the plane coordinate in section-local blocks. General kind: slot into {@link #general}. */
    final float[] plane;
    /** Per general quad: triangle A (nx,ny,nz,d) then triangle B (nx,ny,nz,d), unit normals, d=n.v. */
    final float[] general;
    /** Section-local bounds of every vertex of every omittable quad. */
    final float minX,minY,minZ,maxX,maxY,maxZ;
    /** Longest triangle edge (including the quad diagonal) of any omittable quad. */
    final float maxEdge;
    final int omittable;

    // Render-thread state. A mesh is drawn from at most one uploaded list at a time.
    FaceSkipList current,staged;
    boolean queued;
    long queuedEpoch,stagedEpoch;
    /** Index heap and byte offset of {@link #current}'s uploaded list (null when it has none). */
    com.mojang.renderpearl.api.buffers.GpuBuffer listBuffer;
    long listOffset;
    int originX,originY,originZ;
    volatile boolean closed;
    // Arena layout (FaceSkipArena, render thread): the list's place, its slot in the arena's resident set, a staged
    // copy waiting for the end-of-frame upload, and the last face-skip frame that drew this mesh.
    com.mojang.blaze3d.vertex.TlsfAllocator.Allocation arenaAllocation;
    int arenaSlot=-1;
    com.mojang.blaze3d.vertex.StagingBuffer.BufferHandle arenaHandle;
    long lastUse;
    /** face_decisions: this mesh's row (record index * 2 + layer) while it owns it; -1 otherwise (render thread). */
    int decisionRow=-1;

    FaceSkipMesh(int quads,byte[] kind,float[] plane,float[] general,float minX,float minY,float minZ,
                 float maxX,float maxY,float maxZ,float maxEdge,int omittable){
        this.quads=quads;this.kind=kind;this.plane=plane;this.general=general;
        this.minX=minX;this.minY=minY;this.minZ=minZ;this.maxX=maxX;this.maxY=maxY;this.maxZ=maxZ;
        this.maxEdge=maxEdge;this.omittable=omittable;
    }

    public int quadCount(){return quads;}
    int vertexCount(){return quads*4;}
    /** Bytes of the complete (nothing omitted) 32-bit list. */
    long fullListBytes(){return quads*6L*4;}

    static String describe(FaceSkipMesh mesh){
        if(mesh==null)return "none";
        int[] counts=new int[8];for(byte k:mesh.kind)counts[k&7]++;
        return "quads="+mesh.quads+" omittable="+mesh.omittable+" never="+counts[0]+" axis="+(counts[1]+counts[2]+counts[3]+counts[4]+counts[5]+counts[6])+" general="+counts[7];
    }

    /** Writes the original sequential QUADS pattern for quad {@code q} at {@code address}; returns the next address. */
    static long putQuad(long address,int q){
        int v=q*4;
        MemoryUtil.memPutInt(address,v);MemoryUtil.memPutInt(address+4,v+1);MemoryUtil.memPutInt(address+8,v+2);
        MemoryUtil.memPutInt(address+12,v+2);MemoryUtil.memPutInt(address+16,v+3);MemoryUtil.memPutInt(address+20,v);
        return address+24;
    }
}
