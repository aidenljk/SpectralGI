package dev.spectralgi;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;

/**
 * The sun vanilla draws in the sky (real time keeps vanilla's sky and clouds behind the traced image) at its real
 * size: vanilla's sun is a 60 x 60 quad at distance 100 (33 degrees wide, drawn additively); this texture puts a
 * 0.53 degree disc with limb darkening in its centre and a faint aureole (forward scattering in the air) around it,
 * the same sun the tracer uses for light, shadows and reflections (scene.cuh SUN_COS). Replaces the texture of
 * minecraft:textures/environment/sun.png in the texture manager (re-registered if a resource reload replaced it).
 * -Dspectralgi.realSun=false keeps vanilla's square sun.
 */
final class SunTexture {
    private SunTexture() {}
    private static final boolean ENABLED = Settings.flag("realSun", true);
    private static final Identifier SUN = Identifier.ofVanilla("textures/environment/sun.png");
    private static final int SIZE = 1024;
    private static NativeImageBackedTexture ours;

    static void ensure(MinecraftClient client) {
        if (!ENABLED) return;
        var textures = client.getTextureManager();
        if (ours != null && textures.getTexture(SUN) == ours) return;
        NativeImage image = new NativeImage(NativeImage.Format.RGBA, SIZE, SIZE, false);
        final double degreesPerPixel = 2 * Math.toDegrees(Math.atan(30.0 / 100.0)) / SIZE;
        final double radius = .2667 / degreesPerPixel;         // pixels
        for (int y = 0; y < SIZE; ++y) for (int x = 0; x < SIZE; ++x) {
            double dx = x + .5 - SIZE / 2.0, dy = y + .5 - SIZE / 2.0, r = Math.sqrt(dx * dx + dy * dy);
            double cr, cg, cb, a;
            if (r < radius + .5) {
                // disc with limb darkening I(mu) = 1 - .6 (1 - mu), antialiased edge
                double mu = Math.sqrt(Math.max(0, 1 - Math.min(1, r / radius) * Math.min(1, r / radius)));
                double limb = 1 - .6 * (1 - mu), edge = Math.clamp(radius + .5 - r, 0, 1);
                cr = 1; cg = .97 * limb + .03; cb = .90 * limb + .05; a = edge * (.75 + .25 * limb);
            } else {
                // aureole: falls off with the angle from the disc (~ theta^-2), warm, faint
                double theta = r * degreesPerPixel;
                a = Math.min(.35, .045 / Math.pow(theta, 2)) * Math.exp(-theta / 6);
                cr = 1; cg = .88; cb = .70;
            }
            int ia = (int)Math.round(Math.clamp(a, 0, 1) * 255);
            int ir = (int)Math.round(cr * 255), ig = (int)Math.round(cg * 255), ib = (int)Math.round(cb * 255);
            image.setColor(x, y, ia << 24 | ib << 16 | ig << 8 | ir);       // ABGR
        }
        ours = new NativeImageBackedTexture(image);
        textures.registerTexture(SUN, ours);
        SpectralClient.LOG.info("Real-size sun: 0.53 degree disc in vanilla's sun quad");
    }
}
