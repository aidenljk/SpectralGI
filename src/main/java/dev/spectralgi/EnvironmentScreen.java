package dev.spectralgi;

import dev.spectralgi.api.AngularDisc;
import dev.spectralgi.api.Environment;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;
import net.minecraft.util.Util;

/** Live environment controls independent of the resolution and tracing presets. */
final class EnvironmentScreen extends Screen {
    private static final String PREFIX = "spectralgi.environment.";
    private final Screen parent;
    enum Page { SKY, WEATHER, WATER, TERRAIN }
    private Page current = Page.SKY;
    private ButtonWidget fogBase, fogScale, fogG;
    private ButtonWidget radius, ice, cloudSize, cover, base, thickness, convection;
    private ButtonWidget archive, distance, aerial, capture, sampling, modelLimit;
    private ButtonWidget spectrum, waveHeight, mesh, interactions, waterfalls, spray, mist, whitecaps;
    private ButtonWidget fallBubbles, wakeBubbles;
    private int left, top, column, row, bottom, index;

    EnvironmentScreen(Screen parent) {
        super(Lang.text(PREFIX + "title"));
        this.parent = parent;
    }

    @Override protected void init() {
        index = 0;
        column = Math.clamp((width - 32) / 2, 92, 180);
        int rows = current == Page.WATER ? 10 : 9; // tabs, paired controls, actions
        row = Math.clamp((height - 54) / rows, 14, 24);
        left = width / 2 - column - 4;
        top = Math.max(5, (height - 50 - rows*row) / 2);
        bottom = top + 50 + rows*row;
        tab(Page.SKY, "skyTab");
        tab(Page.WEATHER, "weatherTab");
        tab(Page.WATER, "waterTab");
        tab(Page.TERRAIN, "terrainTab");
        switch (current) {
            case SKY -> skyPage();
            case WEATHER -> weatherPage();
            case WATER -> waterPage();
            case TERRAIN -> terrainPage();
        }
        dependencies();
        int y = bottom - row - 2;
        addDrawableChild(ButtonWidget.builder(Lang.text(PREFIX + "folder"), b -> {
            var directory = GraphicsBridge.directory();
            try {
                java.nio.file.Files.createDirectories(directory);
                Util.getOperatingSystem().open(directory.toFile());
            } catch (java.io.IOException e) { SpectralClient.LOG.warn("Cannot open graphics pack folder", e); }
        }).dimensions(left, y, column, Math.min(row, 20)).build());
        addDrawableChild(ButtonWidget.builder(ScreenTexts.DONE, b -> close())
                .dimensions(left + column + 8, y, column, Math.min(row, 20)).build());
    }
    private void tab(Page page, String label) {
        int span = 2 * column + 12, count = Page.values().length;
        int start = span * page.ordinal() / count;
        int end = span * (page.ordinal() + 1) / count;
        addDrawableChild(ButtonWidget.builder(Lang.text(PREFIX + label), b -> page(page))
                .dimensions(left + start, top + 20, end - start - 4, Math.min(20, row)).build()).active = page != current;
    }

    void page(Page page) {
        current = page;
        clearAndInit();
    }

    private void skyPage() {
        flag("atmosphere", () -> WeatherState.sky, v -> WeatherState.sky = v);
        number("turbidity", () -> WeatherState.turbidity, v -> WeatherState.turbidity = v, 1,1.6f,2.2f,3,5,8,12);
        flag("stellarSky", () -> WeatherState.stellar, v -> WeatherState.stellar = v);
        number("stars", () -> WeatherState.stars, v -> WeatherState.stars = v, 0,.5f,1,1.5f,2,4);
        flag("lunarPhase", () -> WeatherState.lunar, v -> WeatherState.lunar = v);
        number("moonDiameter", () -> WeatherState.moonDiameter, v -> WeatherState.moonDiameter = v,
                .49f,Environment.EARTH_MOON_DIAMETER,.56f,.8f,1,1.25f,1.5f,2,3,
                Environment.GAME_MOON_DIAMETER,4,5,Environment.VANILLA_MOON_DIAMETER,
                Environment.MAX_MOON_DIAMETER).setTooltip(moonTip());
        number("aurora", () -> WeatherState.aurora, v -> WeatherState.aurora = v, 0,.25f,.5f,1,1.5f,2.5f,4);
        number("layerDensity", () -> WeatherState.fogDensity, v -> WeatherState.fogDensity = v,
                0,.001f,.002f,.004f,.008f,.012f,.02f,.04f,.08f)
                .setTooltip(Tooltip.of(Lang.text(PREFIX + "layerDensity.tip")));
        fogBase = number("layerBase", () -> WeatherState.fogBase, v -> WeatherState.fogBase = v,
                -32,0,32,48,56,60,62,63,64,66,68,72,80,96,128,160,192,256,320);
        fogScale = number("layerScale", () -> WeatherState.fogScale, v -> WeatherState.fogScale = v,
                .5f,1,2,4,6,8,16,32,64);
        fogG = number("layerG", () -> WeatherState.fogG, v -> WeatherState.fogG = v, -.25f,0,.3f,.5f,.65f,.75f,.85f,.9f);
        fogBase.setTooltip(Tooltip.of(Lang.text("spectralgi.offline.fog_height.tip")));
        fogScale.setTooltip(Tooltip.of(Lang.text("spectralgi.offline.fog_falloff.tip")));
        fogG.setTooltip(Tooltip.of(Lang.text("spectralgi.offline.fog_g.tip")));
    }

    private void weatherPage() {
        flag("volumetricClouds", () -> WeatherState.clouds, v -> WeatherState.clouds = v);
        cover = number("cloudCover", () -> WeatherState.cover, v -> WeatherState.cover = v, 0,.18f,.32f,.43f,.58f,.76f,1);
        base = number("cloudBase", () -> WeatherState.base, v -> WeatherState.base = v, 96,128,160,192,224,288,384);
        thickness = number("cloudThickness", () -> WeatherState.thickness, v -> WeatherState.thickness = v, 8,20,38,62,96,128,192);
        radius = number("cloudRadius", () -> WeatherState.cloudRadius, v -> WeatherState.cloudRadius = v,
                0, 6, 8, 10, 12, 14);
        radius.setTooltip(Tooltip.of(Lang.text(PREFIX + "cloudRadius.tip")));
        ice = option("cloudIce", () -> WeatherState.cloudIce < 0 ? ScreenTexts.OFF :
                Math.round(100 * WeatherState.cloudIce) + "%", () -> {
            float f = WeatherState.cloudIce;
            WeatherState.cloudIce = f < 0 ? 0 : f < .1f ? .1f : f < .25f ? .25f :
                    f < .5f ? .5f : f < .75f ? .75f : f < 1 ? 1 : -1;
            Settings.put("cloudIce", WeatherState.cloudIce);
        });
        ice.setTooltip(Tooltip.of(Lang.text(PREFIX + "cloudIce.tip")));
        cloudSize = number("cloudScale", () -> WeatherState.scale, v -> WeatherState.scale = v,
                .25f, .5f, .75f, 1, 1.5f, 2, 4);
        convection = flag("convection", () -> WeatherState.convection, v -> WeatherState.convection = v);
        convection.setTooltip(Tooltip.of(Lang.text(PREFIX + "convection.tip")));
        number("windSpeed", () -> WeatherState.wind, v -> WeatherState.wind = v, 0,1.5f,3.8f,6,9,15,21);
        number("windHeading", () -> (float)Math.round(Math.toDegrees(WeatherState.heading)),
                v -> WeatherState.heading = (float)Math.toRadians(v), 0,24,45,90,135,180,225,270,315);
        flag("precipitation", () -> WeatherState.particles, v -> WeatherState.particles = v);
        number("rainScale", () -> WeatherState.rainScale, v -> WeatherState.rainScale = v, .25f,.5f,1,1.5f,2,3);
        flag("rainbows", () -> WeatherState.rainbows, v -> WeatherState.rainbows = v);
        option("rainShutter", () -> Math.round(WeatherState.shutter * 10000) / 10f, () -> {
            float next = .001f;
            for (float step : new float[]{.002f, .004f, .008f, .0125f, .0167f, .025f, .0333f, .05f})
                if (step > WeatherState.shutter + .00001f) { next = step; break; }
            WeatherState.shutter = next;
            Settings.put("rainShutter", next);
        });
    }

    private void waterPage() {
        flag("waterWaves", () -> WeatherState.waves, v -> WeatherState.waves = v);
        waveHeight = number("waveAmplitude", () -> WeatherState.swell, v -> WeatherState.swell = v, 0,.3f,.6f,1,1.4f,2,3);
        mesh = option("waterGeometry", () -> WeatherState.geometry == 0 ? ScreenTexts.OFF
                : Text.literal(WeatherState.geometry == 1 ? "8x8" : "16x16"), () -> {
            WeatherState.geometry = (WeatherState.geometry + 1) % 3;
            Settings.put("waterGeometry", (float)WeatherState.geometry);
        });
        spectrum = flag("waveSpectrum", () -> WeatherState.spectrum, v -> WeatherState.spectrum = v);
        spectrum.setTooltip(Tooltip.of(Lang.text(PREFIX + "waveSpectrum.tip")));
        interactions = flag("waterInteractions", () -> WeatherState.interactions, v -> WeatherState.interactions = v);
        waterfalls = flag("waterfalls", () -> WeatherState.waterfalls, v -> WeatherState.waterfalls = v);
        spray = flag("spray", () -> WeatherState.spray, v -> WeatherState.spray = v);
        mist = flag("mist", () -> WeatherState.mist, v -> WeatherState.mist = v);
        fallBubbles = number("fallBubbles", () -> WeatherState.fallBubbles, v -> WeatherState.fallBubbles = v,
                0, .25f, .5f, 1, 1.5f, 2, 3, 4);
        wakeBubbles = number("wakeBubbles", () -> WeatherState.wakeBubbles, v -> WeatherState.wakeBubbles = v,
                0, .25f, .5f, 1, 1.5f, 2, 3, 4);
        fallBubbles.setTooltip(Tooltip.of(Lang.text(PREFIX + "fallBubbles.tip")));
        wakeBubbles.setTooltip(Tooltip.of(Lang.text(PREFIX + "wakeBubbles.tip")));
        whitecaps = number("whitecaps", () -> WeatherState.whitecaps, v -> WeatherState.whitecaps = v,
                0, .25f, .5f, 1, 1.5f, 2, 3);
        whitecaps.setTooltip(Tooltip.of(Lang.text(PREFIX + "whitecaps.tip")));
        flag("naturalWater", () -> WeatherState.naturalWater, v -> WeatherState.naturalWater = v)
                .setTooltip(Tooltip.of(Lang.text(PREFIX + "naturalWater.tip")));
        flag("wetSurfaces", () -> WeatherState.wet, v -> WeatherState.wet = v);
        flag("roughGlass", () -> WeatherState.roughGlass, v -> WeatherState.roughGlass = v);
        flag("roughDiffuse", () -> WeatherState.roughDiffuse, v -> WeatherState.roughDiffuse = v)
                .setTooltip(Tooltip.of(Lang.text(PREFIX + "roughDiffuse.tip")));
        number("subsurface", () -> WeatherState.subsurface, v -> WeatherState.subsurface = v, 0,.25f,.5f,.75f,1);
    }

    private void terrainPage() {
        distance = option("distantChunks", () -> DistantTerrain.radius == 0 ? ScreenTexts.OFF
                : Integer.toString(DistantTerrain.radius), () -> {
            int r = DistantTerrain.radius;
            DistantTerrain.radius = r < 32 ? 32 : r < 48 ? 48 : r < 64 ? 64 : r < 96 ? 96 : 0;
            Settings.put("distantChunks",DistantTerrain.radius);
        });
        archive = flag("storedTerrain", () -> DistantTerrain.stored, v -> DistantTerrain.stored = v);
        archive.setTooltip(Tooltip.of(Lang.text(PREFIX + "storedTerrain.tip")));
        distance.setTooltip(Tooltip.of(Lang.text(PREFIX + "distantChunks.tip")));
        aerial = flag("aerialPerspective", () -> WeatherState.aerial, v -> WeatherState.aerial = v);
        aerial.setTooltip(Tooltip.of(Lang.text(PREFIX + "aerialPerspective.tip")));
        capture = flag("captureHorizon", () -> WorldHorizon.export, v -> WorldHorizon.export = v);
        capture.setTooltip(Tooltip.of(Lang.text(PREFIX + "captureHorizon.tip")));
        option("secondaryTerrain", () -> SecondaryTerrain.enabled()
                ? Lang.text(PREFIX + (SecondaryTerrain.mode == 2 ? "depth" : "surface"))
                : ScreenTexts.OFF, () -> {
            SecondaryTerrain.mode = (SecondaryTerrain.mode + 1) % 3;
            Settings.put("secondaryTerrain", SecondaryTerrain.mode);
        }).active = SecondaryTerrain.BUILDS > 0;
        flag("snowCoating", () -> WeatherState.powder, v -> WeatherState.powder = v)
                .setTooltip(Tooltip.of(Lang.text(PREFIX + "snowCoating.tip")));
        number("highlightRolloff", () -> WeatherState.rolloff, v -> WeatherState.rolloff = v, 0,.25f,.5f,.75f,1);
        flag("perceptualDisplay", () -> WeatherState.perceptual, v -> WeatherState.perceptual = v)
                .setTooltip(Tooltip.of(Lang.text(PREFIX + "perceptualDisplay.tip")));
        flag("daylightBalance", () -> WeatherState.daylightBalance, v -> WeatherState.daylightBalance = v)
                .setTooltip(Tooltip.of(Lang.text(PREFIX + "daylightBalance.tip")));
        if (GraphicsBridge.requiresSpectralWalk()) {
            option("spectralLive", () -> Lang.text(PREFIX + "byPack"), () -> {}).active = false;
        } else {
            flag("spectralLive", () -> SpectralClient.spectralLive, v -> SpectralClient.spectralLive = v);
        }
        if (GraphicsBridge.program().stages().contains(dev.spectralgi.api.GraphicsProgram.Stage.ROULETTE)) {
            option("spectralSampling", () -> Lang.text(PREFIX + "byPack"), () -> {}).active = false;
            sampling = null;
        } else {
            sampling = option("spectralSampling", () -> Lang.text(PREFIX + "sampling." + SpectralClient.spectralSampling), () -> {
                SpectralClient.spectralSampling = (SpectralClient.spectralSampling + 1) % 3;
                Settings.put("spectralSampling", SpectralClient.spectralSampling);
            });
            sampling.setTooltip(Tooltip.of(Lang.text(PREFIX + "spectralSampling.tip")));
        }
        flag("blockModels", () -> BlockModels.enabled, v -> BlockModels.enabled = v)
                .setTooltip(Tooltip.of(Lang.text(PREFIX + "blockModels.tip")));
        modelLimit = option("liveBlockModelLimit",
                () -> BlockModels.liveLimit == 0 ? ScreenTexts.OFF : Integer.toString(BlockModels.liveLimit), () -> {
                    int n = BlockModels.liveLimit;
                    BlockModels.liveLimit = n < 32 ? 32 : n < 64 ? 64 : n < 128 ? 128 : n < 256 ? 256 : n < 512 ? 512 : 0;
                    Settings.put("liveBlockModelLimit", BlockModels.liveLimit);
                });
        modelLimit.setTooltip(Tooltip.of(Lang.text(PREFIX + "liveBlockModelLimit.tip")));
    }

    private void dependencies() {
        if (current == Page.SKY) fogBase.active = fogScale.active = fogG.active = WeatherState.fogDensity > 0;
        if (current == Page.WEATHER) {
            convection.active = ice.active = cloudSize.active = cover.active = base.active = thickness.active = WeatherState.clouds;
            radius.active = WeatherState.clouds && WeatherState.cloudIce < 0;
        }
        if (current == Page.TERRAIN) {
            if (sampling != null) sampling.active = !SpectralClient.reference &&
                    (SpectralClient.spectralLive || GraphicsBridge.requiresSpectralWalk());
            archive.active = WeatherState.sky && DistantTerrain.radius > 0 && DistantTerrain.available();
            distance.active = aerial.active = capture.active = WeatherState.sky;
            modelLimit.active = BlockModels.enabled && LiveEntities.enabled;
        }
        if (current != Page.WATER) return;
        spectrum.active = waveHeight.active = mesh.active = interactions.active = waterfalls.active = WeatherState.waves;
        boolean hull = WeatherState.waves && WeatherState.interactions;
        mist.active = fallBubbles.active = WeatherState.waves && WeatherState.waterfalls;
        wakeBubbles.active = hull;
        spray.active = mist.active || hull;
        whitecaps.active = hull || (WeatherState.waves && WeatherState.spectrum && WeatherState.swell > 0);
    }

    private Tooltip moonTip() {
        String tip=Lang.get(PREFIX+"moonDiameter.tip");
        float[] lens=SpectralClient.lastLens();
        int h=client==null?0:client.getWindow().getFramebufferHeight();
        if (h>0 && lens!=null && lens[12]>0 && Float.isFinite(lens[12])) {
            var moon=new AngularDisc(WeatherState.moonDiameter);
            tip+="\n"+Lang.get(PREFIX+"moonFootprint",h,Math.toDegrees(2*Math.atan(lens[12])),
                    moon.diameterPixels(h,lens[12]),moon.areaPixels(h,lens[12],0));
        }
        return Tooltip.of(Text.literal(tip));
    }
    private ButtonWidget option(String key, Supplier<Object> value, Runnable edit) {
        int x = left + (index % 2)*(column + 8), y = top + 26 + row + index/2*row;
        ++index;
        return addDrawableChild(ButtonWidget.builder(Lang.text(PREFIX + key, value.get()), b -> {
            edit.run();
            if (key.equals("moonDiameter")) b.setTooltip(moonTip());
            dependencies();
            WeatherState.settingsChanged();
            b.setMessage(Lang.text(PREFIX + key, value.get()));
        }).dimensions(x, y, column, Math.min(row, 20)).build());
    }
    private ButtonWidget flag(String key, BooleanSupplier get, Consumer<Boolean> set) {
        return option(key, () -> ScreenTexts.onOrOff(get.getAsBoolean()), () -> {
            set.accept(!get.getAsBoolean());
            Settings.put(key, get.getAsBoolean());
        });
    }
    private ButtonWidget number(String key, Supplier<Float> get, Consumer<Float> set, float... steps) {
        return option(key, () -> {
            float v = get.get();
            return v == (int)v ? Integer.toString((int)v) : Float.toString(v);
        }, () -> {
            float next = steps[0];
            for (float step : steps) if (step > get.get() + .0001f) { next = step; break; }
            set.accept(next);
            Settings.put(key, next);
        });
    }

    @Override public boolean shouldPause() { return false; }
    @Override public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(left - 8, top - 4, left + 2*column + 16, bottom + 4, 0xB0101418);
    }
    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, top + 4, 0xFFFFFF);
        var error = GraphicsBridge.error();
        String state = error == null ? Lang.get(PREFIX + "status", GraphicsBridge.activeProviders(), GraphicsBridge.localStages())
                : Lang.get(PREFIX + "error", error);
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(state, 2*column + 4)),
                width / 2, bottom - row - 16, error == null ? 0xAADBD3 : 0xFFB093);
    }
    @Override public void close() {
        Settings.save();
        if (client != null) client.setScreen(parent);
    }
}
