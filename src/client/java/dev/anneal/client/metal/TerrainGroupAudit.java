package dev.anneal.client.metal;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/** Declines optimization when pinned26.3 hash-only grouping is ambiguous. Identity-safe
 * regrouping cannot reproduce an incompatible collision, including a collision across layers.
 * Rejection means run the complete original preparation; no partially prepared stream is used.
 */
final class TerrainGroupAudit {
    static final int MAX_GROUPS=4096;
    private record Identity(Object vertex,Object index,Object type,Object layer) {
        boolean same(Object v,Object i,Object t,Object l){return vertex==v&&index==i&&type==t&&layer==l;}
    }
    private final Int2ObjectOpenHashMap<Identity> groups=new Int2ObjectOpenHashMap<>();
    private final int capacity;
    private boolean rejected,transparentSeen;
    TerrainGroupAudit(){this(MAX_GROUPS);}
    TerrainGroupAudit(int capacity){if(capacity<1||capacity>MAX_GROUPS)throw new IllegalArgumentException("terrain group audit capacity");this.capacity=capacity;}
    void clear(){groups.clear();rejected=false;transparentSeen=false;}
    static int vanillaHash(Object vertex,Object index,Object type){
        int hash=31*173+vertex.hashCode();
        if(index!=null){hash=31*hash+index.hashCode();hash=31*hash+type.hashCode();}
        return hash;
    }
    boolean admit(Object vertex,Object index,Object type,Object layer,boolean orderedTransparent){
        if(rejected)return false;
        if(vertex==null||layer==null||(index==null)!=(type==null))throw new IllegalArgumentException("terrain group identity");
        int hash=vanillaHash(vertex,index,type);
        // Vanilla initializes lastTransparentGroupHash to zero and immediately reads getLast()
        // if its first transparent key is zero. Do not silently give that case different behavior.
        if(orderedTransparent){if(!transparentSeen&&hash==0){rejected=true;return false;}transparentSeen=true;}
        Identity previous=groups.get(hash);
        if(previous!=null){if(previous.same(vertex,index,type,layer))return true;rejected=true;return false;}
        if(groups.size()==capacity){rejected=true;return false;}
        groups.put(hash,new Identity(vertex,index,type,layer));return true;
    }
}
