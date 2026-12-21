package dev.anneal.client.mixin;

import com.mojang.renderpearl.api.device.*;
import dev.anneal.client.bench.CommonOffscreenSurface;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(Minecraft.class)
public class CommonOffscreenMixin {
    @Redirect(method="<init>",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/device/GpuDevice;createSurface(JLjava/util/function/BooleanSupplier;Z)Lcom/mojang/renderpearl/api/device/GpuSurface;"))
    private GpuSurface anneal$offscreenSurface(GpuDevice device,long window,BooleanSupplier iconified,boolean preferDXGI) {
        return CommonOffscreenSurface.wrap(device,device.createSurface(window,iconified,preferDXGI),net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir());
    }
}
