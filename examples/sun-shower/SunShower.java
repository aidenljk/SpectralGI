package example;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.SpectralExtension;

/**
 * A persistent cinematic sun shower. Overrides only the client's environment,
 * without changing world weather, simulation ticks or the server clock.
 */
public final class SunShower implements SpectralExtension {
    @Override public void environment(Frame frame, Environment env) {
        if (!frame.dimension().equals("minecraft:overworld") || frame.thunder() > 0) return;
        // A narrow rain shaft can be much denser than the regional cloud cover.
        // Retain the player's settings for particles, rainbow scattering and wind.
        env.sky(true, 2.1f).clouds(true, .23f, 196, 78, 1.2f)
                .rain(.14f).weather(.41f, 0, 0, .86f);
    }
}
