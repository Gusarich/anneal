package dev.anneal.client.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;
import dev.anneal.client.fast.FastVertexWriter;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Bulk vertex reservation for the byte-exact fast paths (see {@link FastVertexWriter}). */
@Mixin(BufferBuilder.class)
public abstract class BufferBuilderFastMixin implements FastVertexWriter.Builder {
    @Shadow @Final private ByteBufferBuilder buffer;
    @Shadow private long vertexPointer;
    @Shadow private int vertices;
    @Shadow @Final private PrimitiveTopology primitiveTopology;
    @Shadow @Final private int vertexSize;
    @Shadow @Final private int initialElementsToFill;
    @Shadow private int elementsToFill;
    @Shadow private boolean building;
    @Shadow @Final private @Nullable VertexFormatElement[] elements;
    @Unique private FastVertexWriter.@Nullable Layout anneal$vertexLayout;
    @Unique private FastVertexWriter.@Nullable Layout anneal$glyphLayout;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void anneal$layouts(ByteBufferBuilder buffer, PrimitiveTopology primitiveTopology, VertexFormat format, CallbackInfo ci) {
        int[] offsets = new int[FastVertexWriter.SEMANTICS];
        for (int i = 0; i < offsets.length; i++) offsets[i] = elements[i] == null ? -1 : elements[i].offset();
        anneal$vertexLayout = FastVertexWriter.layout(initialElementsToFill, vertexSize, offsets, FastVertexWriter.VERTEX_ELEMENTS);
        anneal$glyphLayout = FastVertexWriter.layout(initialElementsToFill, vertexSize, offsets, FastVertexWriter.GLYPH_ELEMENTS);
    }

    @Override
    public FastVertexWriter.@Nullable Layout anneal$vertexLayout() {
        return anneal$vertexLayout;
    }

    @Override
    public FastVertexWriter.@Nullable Layout anneal$glyphLayout() {
        return anneal$glyphLayout;
    }

    @Override
    public long anneal$reserve(int count) {
        // Vanilla's beginVertex: endLastVertex throws on an incomplete vertex and LINES duplicates
        // vertices, so both stay on the vanilla path, as does the 16777215-vertex limit.
        if (!building || primitiveTopology != PrimitiveTopology.QUADS || count <= 0) return 0L;
        if (vertices != 0 && elementsToFill != 0) return 0L;
        if (vertices > 16777215 - count) return 0L;
        long base = buffer.reserve(vertexSize * count);
        vertices += count;
        vertexPointer = base + (long) vertexSize * (count - 1);
        elementsToFill = 0;
        return base;
    }
}
