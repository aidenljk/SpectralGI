package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.entity.Entity;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Convert only local water-entry sprites. Keep the sound, game event,
 * fishing line, currents, breathing and all other particle sources. */
@Mixin(Entity.class)
abstract class WaterEntryMixin {
    @Redirect(method = "method_5746", require = 0, remap = false,
            at = @At(value = "INVOKE", remap = false,
                    target = "Lnet/minecraft/class_1937;method_8406(Lnet/minecraft/class_2394;DDDDDD)V"))
    private void spectralgi$entry(World world, ParticleEffect effect,
                                  double x, double y, double z, double vx, double vy, double vz) {
        if (world.isClient && (effect == ParticleTypes.SPLASH || effect == ParticleTypes.BUBBLE)
                && SpectralClient.waterEntry((Entity)(Object)this)) return;
        world.addParticle(effect,x,y,z,vx,vy,vz);
    }
}
