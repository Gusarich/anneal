package dev.anneal.client.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import dev.anneal.client.metal.StagedDirectUploads;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The pool already proves completion before either destination is acquired. */
@Mixin(StagedVertexBuffer.class)
public abstract class StagedDirectUploadMixin {
    @Redirect(method="uploadDrawsToBuffers",at=@At(value="INVOKE",
        target="Lcom/mojang/renderpearl/api/commands/CommandEncoder;copyToBuffer(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;)V"),
        require=2,expect=2)
    private void anneal$sharedCopy(CommandEncoder encoder,GpuBufferSlice source,GpuBufferSlice destination){
        if(!StagedDirectUploads.copy(source,destination))encoder.copyToBuffer(source,destination);
    }
}
