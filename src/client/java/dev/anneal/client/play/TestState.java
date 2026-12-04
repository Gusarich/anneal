package dev.anneal.client.play;

import net.minecraft.client.Minecraft;

/** Plan state shared with commands, world setup and pixel checks. */
public final class TestState {
    private static volatile boolean planArmedOrRunning, worldFrozenByPlan;

    private TestState() {}

    static void publish(boolean plan, boolean frozen) {
        planArmedOrRunning = plan;
        worldFrozenByPlan = frozen;
    }

    public static boolean planArmedOrRunning() { return planArmedOrRunning; }

    public static boolean worldFrozenByPlan() {
        if (!worldFrozenByPlan) return false;
        var level = Minecraft.getInstance().level;
        return worldFrozenByPlan && level != null && level.tickRateManager().isFrozen();
    }
}
