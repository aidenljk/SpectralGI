package dev.spectralgi;

import java.util.ArrayList;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.EntryListWidget;

/** Scripted UI check for -Dspectralgi.qaMovieScreen=true in a PromoQa instance. */
final class MovieScreenQa {
    private MovieScreenQa() {}

    private static OfflineSettingsScreen screen(MinecraftClient client) {
        if (client.currentScreen instanceof OfflineSettingsScreen s) return s;
        throw new AssertionError("Expected the offline settings screen");
    }

    private static EntryListWidget<?> list(MinecraftClient client) {
        for (var child : screen(client).children()) if (child instanceof EntryListWidget<?> l) return l;
        throw new AssertionError("Missing options");
    }

    private static ButtonWidget button(MinecraftClient client, String key) {
        var buttons = new ArrayList<ButtonWidget>();
        SpectralClient.collect(list(client),buttons);
        String prefix = Lang.get("spectralgi.offline." + key) + ": ";
        for (var b : buttons) if (b.getMessage().getString().startsWith(prefix)) return b;
        throw new AssertionError("Missing " + prefix);
    }

    private static double scroll;

    static void edit(MinecraftClient client) {
        var s = screen(client).s;
        for (int i=0; i<3; i++) {
            button(client,"files").onPress();
            if (!s.png && !s.exr) throw new AssertionError("Missing output");
            if (s.png && !s.exr) break;
        }
        var list = list(client);
        list.setScrollAmount(.60 * list.getMaxScroll());
        scroll = list.getScrollAmount();
        for (int i=0; i<6 && s.shutter.angle()!=180; i++) button(client,"shutter").onPress();
        button(client,"time_samples").onPress();
        if (!s.interpolate) button(client,"interpolate").onPress();
        for (int i=0; i<3 && s.movieDenoiser!=OfflineSettings.Denoiser.OIDN; i++)
            button(client,"movie_denoiser").onPress();
    }

    static void verify(MinecraftClient client) {
        var s = screen(client).s;
        var shutter = button(client,"shutter");
        if (s.shutter.angle()!=180 || !s.interpolate || !s.png || s.exr ||
                s.movieDenoiser!=OfflineSettings.Denoiser.OIDN || Math.abs(scroll-list(client).getScrollAmount())>1)
            throw new AssertionError("Offline options or scroll did not survive layout");
        SpectralClient.LOG.info("PROMO: movie {} y={} scroll={} samples={} PNG only, cinema {}",
                shutter.getMessage().getString(),shutter.getY(),scroll,s.shutter.samples(),s.movieDenoiser);
    }
}
