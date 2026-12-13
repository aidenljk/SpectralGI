package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.client.render.Camera;
import net.minecraft.entity.Entity;
import net.minecraft.world.BlockView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Film captures place the camera themselves (SpectralClient.filmCamera); otherwise the game's camera is untouched. */
@Mixin(Camera.class)
abstract class CameraMixin {
    @Invoker(value = "method_19327", remap = false)
    protected abstract void spectralgi$setPos(double x, double y, double z);
    @Invoker(value = "method_19325", remap = false)
    protected abstract void spectralgi$setRotation(float yaw, float pitch);

    @Inject(method = "method_19321", at = @At("TAIL"), remap = false)
    private void spectralgi$film(BlockView area, Entity focused, boolean thirdPerson, boolean inverseView, float tickDelta,
                                 CallbackInfo ci) {
        double[] pose = SpectralClient.filmCamera(tickDelta);
        if (pose == null) return;
        spectralgi$setPos(pose[0], pose[1], pose[2]);
        spectralgi$setRotation((float)pose[3], (float)pose[4]);
    }
}
