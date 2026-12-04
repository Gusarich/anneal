package dev.anneal.client.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;

/** Render-thread hooks after each complete vanilla client tick, including the title screen. */
public final class EndOfTick {
    private static final List<Consumer<Minecraft>> HOOKS = new ArrayList<>();

    private EndOfTick() {}

    public static void register(Consumer<Minecraft> hook) { HOOKS.add(hook); }

    public static void run(Minecraft mc) {
        for (var hook : HOOKS) hook.accept(mc);
    }
}
