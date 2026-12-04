package dev.anneal.client.metal;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;

/** Zero RGB is an identity only for the verified stock shader and blend state.
 * Visible darkening and border warnings still draw. Resource overrides keep
 * their ordinary draw, including while a shader reload is in progress.
 */
public final class NoopVignette {
    private static final boolean ON = !dev.anneal.BuildProfile.DEVELOPMENT
        || ExperimentalBundle.option("ANNEAL_GUI_NOOP_VIGNETTE");
    private static final Identifier SHADER = Identifier.withDefaultNamespace("core/position_tex_color");
    private static final List<ColorTargetState> TARGET = List.of(new ColorTargetState(
        new BlendFunction(BlendFactor.ZERO, BlendFactor.ONE_MINUS_SRC_COLOR, BlendFactor.ZERO, BlendFactor.ONE)));
    private static final Map<String, String> SOURCES = Map.of(
        "minecraft:shaders/core/position_tex_color.fsh", "598daa2518ddc018438107cd7e2eb0375b4c083f5c00152662b03c5e0ac8b7ff",
        "minecraft:shaders/core/position_tex_color.vsh", "98df7a3e71c56e710e3957015c22501524f9cf6a8ce92bbca5f46b901e25ff6d");
    private static volatile RenderPipeline preparedPipeline, activePipeline;
    private static long kept, skipped;
    private static int minRgb = 0xffffff, maxRgb;
    private NoopVignette() {}

    static boolean compatiblePipeline(RenderPipeline pipeline) {
        return pipeline != null && pipeline.getDepthStencilState() == null
            && pipeline.getColorTargetStates().size() == 1
            && TARGET.getFirst().equals(pipeline.getColorTargetStates().getFirst())
            && pipeline.getVertexFormatBinding(0) == DefaultVertexFormat.POSITION_TEX_COLOR
            && pipeline.getVertexFormatBindings().stream().filter(java.util.Objects::nonNull).count() == 1
            && pipeline.getShaderDefines().isEmpty()
            && pipeline.getShaders().size() == 2
            && pipeline.getShaders().values().stream().allMatch(SHADER::equals);
    }

    /** Inspect at reload start; publish eligibility only after the new programs apply. */
    public static void inspect(ResourceManager manager) {
        activePipeline = null;
        preparedPipeline = null;
        if (!ON) return;
        RenderPipeline pipeline = RenderPipelines.VIGNETTE;
        if (!compatiblePipeline(pipeline)) return;
        try {
            for (var entry : SOURCES.entrySet()) {
                var resource = manager.getResource(Identifier.parse(entry.getKey()));
                if (resource.isEmpty()) return;
                try (var input = resource.get().open()) {
                    if (!TerrainCompatibility.matches(input.readAllBytes(), entry.getValue())) return;
                }
            }
            preparedPipeline = pipeline;
        } catch (Exception unavailable) {
            // Ordinary drawing is valid when the shader identity cannot be established.
        }
    }

    public static void applied() { activePipeline = preparedPipeline; }

    public static boolean skip(int color, RenderPipeline pipeline) {
        if (!ON || pipeline == null || pipeline != activePipeline) return false;
        int rgb = color & 0xffffff;
        if (dev.anneal.BuildProfile.DEVELOPMENT) {
            minRgb = Math.min(minRgb, rgb);
            maxRgb = Math.max(maxRgb, rgb);
            if (rgb == 0) skipped++; else kept++;
        }
        return rgb == 0;
    }

    static void report() {
        if (dev.anneal.BuildProfile.DEVELOPMENT && ON)
            System.err.printf("ANNEAL_GUI_NOOP_VIGNETTE kept=%d skipped=%d min_rgb=%06x max_rgb=%06x stock_shader_only=1%n",
                kept, skipped, minRgb, maxRgb);
    }
}
