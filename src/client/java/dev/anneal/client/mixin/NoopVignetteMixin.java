package dev.anneal.client.mixin;
import dev.anneal.client.metal.NoopVignette;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.Hud;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Hud.class)
public abstract class NoopVignetteMixin {
    @Redirect(method="extractVignette",at=@At(value="INVOKE",
        target="Lnet/minecraft/client/gui/GuiGraphicsExtractor;blit(Lnet/minecraft/client/gui/GuiPipeline;Lnet/minecraft/resources/Identifier;IIFFIIIII)V"),
        require=1,expect=1)
    private void anneal$skipZeroVignette(GuiGraphicsExtractor graphics,GuiPipeline pipeline,
            Identifier texture,int x,int y,float u,float v,int width,int height,int textureWidth,int textureHeight,int color){
        if(!NoopVignette.skip(color,pipeline))graphics.blit(pipeline,texture,x,y,u,v,width,height,textureWidth,textureHeight,color);
    }
}
