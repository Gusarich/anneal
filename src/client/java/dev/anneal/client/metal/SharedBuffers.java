package dev.anneal.client.metal;

import com.mojang.renderpearl.api.buffers.GpuBuffer;

/** CPU access to the native backend's buffers, which are shared (CPU-visible, coherent) Metal storage. */
public final class SharedBuffers {
    private SharedBuffers() {}

    /** The buffer's CPU address, stable for its lifetime; 0 when it is not an Anneal Metal buffer. Render thread. */
    public static long address(GpuBuffer buffer) {
        return buffer instanceof MetalBuffer metal && metal.handle != 0 ? MetalNative.call(MetalNative.BUFFER_ADDRESS, metal.handle) : 0;
    }
}
