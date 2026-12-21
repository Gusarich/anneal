package dev.anneal.client.metal;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.GuiPipeline;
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
        "minecraft:shaders/core/position_tex_color.fsh", "8b45700fde8fccd1d93e094c71e229201114097ab71eada9e786efbe88da9fa4",
        "minecraft:shaders/core/position_tex_color.vsh", "e41058a6f020e3dceebea807421d7085ca13e56b07c7d80d66e7f0e41a7ba486");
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
        RenderPipeline pipeline = GuiPipeline.VIGNETTE.pipeline();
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

    public static boolean skip(int color, GuiPipeline guiPipeline) {
        return guiPipeline != null && skip(color, guiPipeline.pipeline());
    }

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
