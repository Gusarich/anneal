package dev.anneal.client.metal;

import java.util.ArrayList;
import java.util.List;

/**
 * Deferred full-texture clears.
 *
 * <p>Vanilla clears the main color and depth targets in their own render passes,
 * sometimes twice before any read. On a tile-based GPU each such pass stores the
 * whole attachment to memory and the next pass loads it back. A deferred clear is
 * instead either absorbed by the very next render pass that uses the same attachment
 * over its full area (it becomes that pass's clear load action), or it is executed as
 * its own pass before any other operation can observe the texture. The encoder must
 * call {@link #drain()} and execute the result before every operation other than
 * beginning a render pass and buffer-only transfers.
 */
final class PendingClears<T> {
    record Entry<T>(T texture,int mip,boolean depth,float red,float green,float blue,float alpha,double depthValue) {}

    private final List<Entry<T>> entries=new ArrayList<>();
    private long deferred,absorbed,superseded,flushed;

    boolean isEmpty(){return entries.isEmpty();}
    /** Records a clear; an earlier unobserved clear of the same attachment is dead and is replaced. */
    void defer(Entry<T> entry){
        int index=find(entry.texture(),entry.mip(),entry.depth());
        if(index>=0){
            entries.set(index,entry);
            superseded++;
        }else entries.add(entry);
        deferred++;
    }

    /** Removes the pending clear for an attachment that the next pass will clear or load over its full area. */
    Entry<T> absorb(T texture,int mip,boolean depth){
        int index=find(texture,mip,depth);
        if(index<0)return null;
        absorbed++;
        return entries.remove(index);
    }

    /** Removes a pending clear that an explicit full-area clear in the next pass makes dead. */
    boolean supersede(T texture,int mip,boolean depth){
        int index=find(texture,mip,depth);
        if(index<0)return false;
        entries.remove(index);
        superseded++;
        return true;
    }

    /** Returns and forgets every pending clear; the caller must execute them in order. */
    List<Entry<T>> drain(){
        if(entries.isEmpty())return List.of();
        var result=List.copyOf(entries);
        entries.clear();
        flushed+=result.size();
        return result;
    }

    long deferredCount(){return deferred;}
    long absorbedCount(){return absorbed;}
    long supersededCount(){return superseded;}
    long flushedCount(){return flushed;}

    private int find(T texture,int mip,boolean depth){
        for(int i=0;i<entries.size();i++){
            var entry=entries.get(i);
            if(entry.texture()==texture&&entry.mip()==mip&&entry.depth()==depth)return i;
        }
        return -1;
    }
}
