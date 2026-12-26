package dev.spectralgi.mixin;

import dev.spectralgi.Scene;
import dev.spectralgi.SpectralClient;
import net.minecraft.client.render.*;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.particle.ParticleTypes;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WorldRenderer.class)
abstract class WorldMixin {
    @Invoker(value="method_3251", remap=false)
    protected abstract void spectralgi$drawLayer(RenderLayer layer,double x,double y,double z,
                                                Matrix4f view,Matrix4f projection);
    @Inject(method = "method_3244", at = @At("HEAD"), remap = false)
    private void spectralgi$world(ClientWorld world, CallbackInfo ci) {
        dev.spectralgi.SpectralClient.finishRecording();
        Scene.clear();
    }

    @Inject(method = "method_3279", at = @At("HEAD"), remap = false)
    private void spectralgi$reload(CallbackInfo ci) { Scene.clear(); }

    @Inject(method = "method_22710", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/class_761;method_3251(Lnet/minecraft/class_1921;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V",
            ordinal = 0), remap = false)
    private void spectralgi$sky(RenderTickCounter tick, boolean outline, Camera camera,
            GameRenderer renderer, LightmapTextureManager lightmap, Matrix4f view, Matrix4f projection, CallbackInfo ci) {
        SpectralClient.beforeTerrain(camera);
    }

    @Inject(method = "method_22710", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/class_761;method_3251(Lnet/minecraft/class_1921;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V",
            ordinal = 2, shift = At.Shift.AFTER), remap = false)
    private void spectralgi$terrain(RenderTickCounter tick, boolean outline, Camera camera,
            GameRenderer renderer, LightmapTextureManager lightmap, Matrix4f view, Matrix4f projection, CallbackInfo ci) {
        var eye=camera.getPos();
        SpectralClient.render(tick, camera, view, projection, () ->
                spectralgi$drawLayer(RenderLayer.getTranslucent(),eye.x,eye.y,eye.z,view,projection));
    }

    @Inject(method = "method_22714", at = @At("HEAD"), cancellable = true, remap = false)
    private void spectralgi$precipitation(CallbackInfo ci) {
        if (SpectralClient.customPrecipitation()) ci.cancel();
    }

    // Keep the game's rain audio and steam on hot surfaces. Only suppress the blue splash
    // sprites from tickRainSplashing when the tracer is already drawing impacts.
    @Redirect(method = "method_22713", at = @At(value = "INVOKE", remap = false,
            target = "Lnet/minecraft/class_638;method_8406(Lnet/minecraft/class_2394;DDDDDD)V"),
            remap = false, require = 0)
    private void spectralgi$splash(ClientWorld world, ParticleEffect effect,
                                    double x, double y, double z, double vx, double vy, double vz) {
        if (effect != ParticleTypes.RAIN || !SpectralClient.customPrecipitation())
            world.addParticle(effect, x, y, z, vx, vy, vz);
    }

    // Only suppress the later vanilla cloud pass after a successful traced composite in this frame.
    @Inject(method = "method_3259", at = @At("HEAD"), cancellable = true, remap = false)
    private void spectralgi$clouds(CallbackInfo ci) {
        if (SpectralClient.customSky()) ci.cancel();
    }

    // Vanilla's celestial bodies: push, Y(-90), X(sky angle x 360), sun / moon / stars. The traced sun's path is tilted
    // towards +z (CameraFrame.sunTilt): the same world-space rotation about x goes in front of the Y(-90) rotation
    // (4th MatrixStack.multiply of renderSky), so the sun disc, moon and stars move with it.
    @Redirect(method = "method_3257", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/class_4587;method_22907(Lorg/joml/Quaternionf;)V", ordinal = 3), remap = false)
    private void spectralgi$tiltSky(net.minecraft.client.util.math.MatrixStack stack, org.joml.Quaternionf rotation) {
        float tilt = SpectralClient.skyTilt();
        if (tilt != 0) stack.multiply(new org.joml.Quaternionf().rotationX(tilt));
        stack.multiply(rotation);
    }

    // WorldRenderer.renderEntity: traced entities are part of the path-traced picture, not drawn on top of it
    @Inject(method = "method_22977", at = @At("HEAD"), cancellable = true, remap = false)
    private void spectralgi$tracedEntity(net.minecraft.entity.Entity entity, double x, double y, double z, float tickDelta,
            net.minecraft.client.util.math.MatrixStack matrices, VertexConsumerProvider consumers, CallbackInfo ci) {
        if (SpectralClient.entityTraced(entity)) ci.cancel();
    }
}
