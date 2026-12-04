package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.StagingBuffer;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.anneal.client.metal.DirectUploads;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * direct_uploads (see {@link DirectUploads}): heap-range frees wait in a completion quarantine, and the upload copy runs
 * inside a scope in which {@code MetalEncoder.writeToBuffer} writes the bytes with the CPU.
 */
@Mixin(UberGpuBuffer.class)
public abstract class UberGpuBufferDirectMixin {
    @WrapOperation(method = "freeAllocation", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/vertex/TlsfAllocator;free(Lcom/mojang/blaze3d/vertex/TlsfAllocator$Allocation;)V"))
    private void anneal$deferFree(TlsfAllocator allocator, TlsfAllocator.Allocation allocation, Operation<Void> original) {
        DirectUploads.free(this, () -> original.call(allocator, allocation));
    }

    @Inject(method = "uploadStagedAllocations", at = @At("HEAD"))
    private void anneal$drain(CallbackInfoReturnable<Boolean> cir) {
        DirectUploads.drainHeaps();
    }

    @WrapOperation(method = "uploadStagedAllocations", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/vertex/StagingBuffer$Uploader;copyTo(Lcom/mojang/blaze3d/vertex/StagingBuffer$BufferHandle;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;J)V"))
    private void anneal$directCopy(StagingBuffer.Uploader uploader, StagingBuffer.BufferHandle source, GpuBuffer destination, long offset,
                                   Operation<Void> original) {
        DirectUploads.beginScope();
        try { original.call(uploader, source, destination, offset); }
        finally { DirectUploads.endScope(); }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void anneal$forget(CallbackInfo ci) { DirectUploads.forgetHeaps(this); }
}
