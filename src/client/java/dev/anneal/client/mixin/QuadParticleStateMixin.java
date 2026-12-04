package dev.anneal.client.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.anneal.client.particle.ParticleFast;
import dev.anneal.client.particle.ParticleQuads;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * particle_fast on the single-quad render state: {@code add}'s storage lookup through the layer memo, {@code buildLayer}
 * through {@link ParticleQuads} (ParticleFast and ParticleQuads have the exactness arguments).
 */
@Mixin(QuadParticleRenderState.class)
public abstract class QuadParticleStateMixin implements ParticleFast.StateHooks {
    @Shadow @Final private Map<SingleQuadParticle.Layer, Object> particles;
    @Unique private final ParticleFast.LayerMemo anneal$layerMemo = new ParticleFast.LayerMemo();

    @Shadow protected abstract void renderRotatedQuad(VertexConsumer builder, float x, float y, float z, float xRot, float yRot, float zRot,
                                                      float wRot, float scale, float u0, float u1, float v0, float v1, int color, int lightCoords);

    @Redirect(method = "add", at = @At(value = "INVOKE",
        target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"))
    private Object anneal$storage(Map<Object, Object> map, Object layer, Function<Object, Object> create) {
        return this.anneal$layerMemo.storage(map, layer, create);
    }

    @Inject(method = "buildLayer", at = @At("HEAD"), cancellable = true)
    private void anneal$fastLayer(SingleQuadParticle.Layer layer, VertexConsumer bufferBuilder, CallbackInfo ci) {
        if (ParticleFast.enabled() && ParticleQuads.write(this, this.particles.get(layer), bufferBuilder)) ci.cancel();
    }

    @Override
    public ParticleFast.LayerMemo anneal$memo() {
        return this.anneal$layerMemo;
    }

    @Override
    public Map<?, ?> anneal$particleMap() {
        return this.particles;
    }

    @Override
    public void anneal$vanillaQuad(VertexConsumer builder, float x, float y, float z, float xRot, float yRot, float zRot, float wRot, float scale,
                                   float u0, float u1, float v0, float v1, int color, int lightCoords) {
        this.renderRotatedQuad(builder, x, y, z, xRot, yRot, zRot, wRot, scale, u0, u1, v0, v1, color, lightCoords);
    }
}
