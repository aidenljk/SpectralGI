package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleManager;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.particle.ParticleTypes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Suspended underwater particles are not spawned while the water is path traced (it scatters light itself). */
@Mixin(ParticleManager.class)
abstract class ParticleMixin {
    @Inject(method = "method_3056", at = @At("HEAD"), cancellable = true, remap = false)
    private void spectralgi$noSuspended(ParticleEffect effect, double x, double y, double z, double vx, double vy, double vz,
                                        CallbackInfoReturnable<Particle> cir) {
        if (SpectralClient.tracing() && effect.getType() == ParticleTypes.UNDERWATER) cir.setReturnValue(null);
    }
}
