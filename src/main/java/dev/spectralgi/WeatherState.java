package dev.spectralgi;

import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.HeightFog;
import dev.spectralgi.api.PrecipitationField;
import dev.spectralgi.api.SpectralExtension;
import dev.spectralgi.api.WindTrack;
import java.util.ArrayDeque;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LightningEntity;
import net.minecraft.entity.vehicle.BoatEntity;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;

/** Converts game ticks and local biome weather into a replayable environment.
 *  Offline rendering reconstructs events from the frozen description. */
final class WeatherState {
    static volatile boolean spectrum = Settings.flag("waveSpectrum",true);
    static volatile boolean waves = Settings.flag("waterWaves", true);
    static volatile int geometry = Math.round(Settings.number("waterGeometry", 1, 0, 2));
    static volatile float subsurface = Settings.number("subsurface", 1, 0, 1);
    static volatile float swell = Settings.number("waveAmplitude", 1, 0, 3);
    static volatile float whitecaps = Settings.number("whitecaps", 1, 0, 3);
    static volatile float fallBubbles = Settings.number("fallBubbles", 0, 0, 4);
    static volatile float wakeBubbles = Settings.number("wakeBubbles", 0, 0, 4);
    static volatile float wind = Settings.number("windSpeed", 3.8f, 0, 28);
    static volatile float heading = (float)Math.toRadians(Settings.number("windHeading", 24, -360, 360));
    static volatile boolean waterfalls = Settings.flag("waterfalls", true);
    static volatile boolean spray = Settings.flag("spray", true);
    static volatile boolean mist = Settings.flag("mist", true);
    static volatile boolean interactions = Settings.flag("waterInteractions", true);
    static volatile boolean particles = Settings.flag("precipitation", true);
    static volatile boolean naturalWater = Settings.flag("naturalWater", true);
    static volatile boolean roughDiffuse = Settings.flag("roughDiffuse", true);
    static volatile boolean roughGlass = Settings.flag("roughGlass", true);
    static volatile boolean aerial = Settings.flag("aerialPerspective",true);
    static volatile boolean lunar = Settings.flag("lunarPhase", true);
    static volatile float moonDiameter = Settings.number("moonDiameter",
            Environment.GAME_MOON_DIAMETER, .1f, Environment.MAX_MOON_DIAMETER);
    private static final boolean darkAdaptation = Settings.flag("darkAdaptation", true);
    static volatile boolean daylightBalance = Settings.flag("daylightBalance", true);
    static volatile boolean stellar = Settings.flag("stellarSky", true);
    static volatile boolean rainbows = Settings.flag("rainbows", true);
    static volatile float rainScale = Settings.number("rainScale", 1, 0, 3);
    static volatile float shutter = Settings.number("rainShutter", .0125f, .001f, .05f);
    static volatile boolean perceptual = Settings.flag("perceptualDisplay", true);
    static volatile float rolloff = Settings.number("highlightRolloff", 1, 0, 1);
    static volatile boolean wet = Settings.flag("wetSurfaces", true);
    static volatile boolean powder = Settings.flag("snowCoating", true);
    static volatile boolean sky = Settings.flag("atmosphere", true);
    static volatile boolean clouds = Settings.flag("volumetricClouds", true);
    static volatile boolean convection = Settings.flag("convection", true);
    static volatile float cover = Settings.number("cloudCover", .43f, 0, 1);
    static volatile float base = Settings.number("cloudBase", 192, -256, 2048);
    static volatile float thickness = Settings.number("cloudThickness", 96, 4, 512);
    static volatile float cloudRadius = defaultRadius();
    static volatile float cloudIce = Settings.number("cloudIce", -1, -1, 1);
    static volatile float fogDensity = Settings.number("layerDensity", 0, 0, 10);
    static volatile float fogBase = Settings.number("layerBase", 64, -1e6f, 1e6f);
    static volatile float fogScale = Settings.number("layerScale", 8, .01f, 1e6f);
    static volatile float fogG = Settings.number("layerG", .75f, -.98f, .98f);

    private static float defaultRadius() {
        float value = Settings.number("cloudRadius", 10, 0, 14);
        return value > 0 ? Math.max(6, value) : 0;
    }
    static volatile float scale = Settings.number("cloudScale", 1, .1f, 10);
    static volatile float turbidity = Settings.number("turbidity", 2.2f, 1, 12);
    static volatile float stars = Settings.number("stars", 1, 0, 8);
    static volatile float aurora = Settings.number("aurora", 0, 0, 8);
    private record Impact(double x, double y, double z, long tick, float strength) {}
    private final BoatTrail hull = new BoatTrail();
    private final ArrayDeque<Impact> impacts = new ArrayDeque<>();
    private final ReferenceEnvironment<ClientWorld> environment = new ReferenceEnvironment<>();
    private long lastTick = Long.MIN_VALUE, lastImpact;
    private int lastSource;
    private static int revision;
    static void settingsChanged() { ++revision; }
    private final WindTrack drift = new WindTrack();
    private final ClimateWindow climate = new ClimateWindow();
    private final BlockPos.Mutable climatePos = new BlockPos.Mutable();

    private static byte phase(ClientWorld world, BlockPos pos) {
        return switch (world.getBiome(pos).value().getPrecipitation(pos)) {
            case RAIN -> PrecipitationField.RAIN;
            case SNOW -> PrecipitationField.SNOW;
            default -> PrecipitationField.DRY;
        };
    }

    private final SnowHistory snow = new SnowHistory();
    private double wetness, lastTime = Double.NaN;

    boolean enter(ClientWorld world, long now) {
        boolean changed = environment.enter(world, now);
        if (changed) {
            impacts.clear();
            hull.reset();
            lastTick = now - 1;
            lastImpact = now - 10;
            wetness = 0;
            snow.clear();
            climate.reset();
            drift.reset();
            lastTime = Double.NaN;
        }
        return changed;
    }

    float[] apply(float[] camera, Camera eye, ClientWorld world, float tick, double ox, double oz, boolean reference) {
        long now = world.getTime();
        boolean hideFlash = MinecraftClient.getInstance().options.getHideLightningFlashes().getValue();
        var controls = reference ? new ReferenceEnvironment.Controls(
                revision, hideFlash, CameraFrame.sunTilt, CameraFrame.lightLook) : null;
        float[] replay = environment.replay(camera, controls, ox, oz);
        if (replay != null) return replay;
        float rain = world.getDimension().hasSkyLight() ? camera[25] : 0;
        float thunder = rain > 0 ? world.getThunderGradient(tick) : 0;
        var at = eye.getBlockPos();
        boolean residual = (wet && wetness > .0001) || (powder && snow.active());
        byte here = rain > 0 || residual ? phase(world, at) : PrecipitationField.DRY;
        float local = here == PrecipitationField.RAIN ? rain : here == PrecipitationField.SNOW ? -rain : 0;
        PrecipitationField field = null;
        if ((rain > 0 && (particles || waves || wet || powder)) || residual) {
            field = climate.sample(now, at.getX(), at.getY(), at.getZ(), ox, oz, here,
                    (x, y, z) -> world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)
                            ? phase(world, climatePos.set(x, y, z)) : here);
        }
        // Add the fraction after promotion. At ten days of world time
        // a float cannot represent individual game ticks any more.
        double time = ((double)now + tick) * .05;
        if (Double.isFinite(lastTime)) time = Math.max(lastTime, time);
        double dt = Double.isFinite(lastTime) ? Math.max(0,time-lastTime) : 100;
        float speed = wind+4.5f*rain+5*thunder;
        lastTime = time;
        // Integrate the storm once. A moving camera must not dry the
        // exposed side of the boundary when it steps into a cold biome.
        double target = rain;
        wetness += (target-wetness)*(-Math.expm1(-dt/(target>wetness ? 2.3 : 42)));
        snow.advance(dt, rain);
        if (now != lastTick) {
            lastTick = now;
            while (!impacts.isEmpty() && now-impacts.getFirst().tick() >= 60) impacts.removeFirst();
            if (interactions && waves) sampleWater(world,eye,now);
            else {
                hull.reset();
                impacts.clear();
            }
        }
        boolean flash = !hideFlash && world.getLightningTicksLeft()>0;
        Environment env = Environment.from(camera)
                .wind(heading,speed)
                .sky(sky && world.getDimension().hasSkyLight(),turbidity)
                .clouds(clouds,cover,base,thickness,scale)
                .convection(clouds && convection)
                .night(stars,aurora).stellarSky(stellar)
                .moonPhase(lunar && world.getDimension().hasSkyLight() ? world.getMoonPhase() : -1)
                .darkAdaptation(darkAdaptation && world.getDimension().hasSkyLight())
                .daylightBalance(daylightBalance && sky && world.getDimension().hasSkyLight())
                .moonDiameter(world.getDimension().hasSkyLight() ? moonDiameter : Environment.LEGACY_MOON_DIAMETER)
                .weather(local,thunder,flash ? 1 : 0,field != null || here == PrecipitationField.RAIN ? (float)wetness : 0)
                .precipitationField(field)
                .precipitation(particles && world.getDimension().hasSkyLight(),rainScale).shutter(shutter)
                .rainbows(rainbows)
                .aerialPerspective(sky && world.getDimension().hasSkyLight() && aerial)
                .roughGlass(roughGlass).roughDiffuse(roughDiffuse).naturalWater(naturalWater)
                .subsurface(subsurface).wetSurfaces(wet).waves(waves,swell)
                .waveSpectrum(waves && spectrum).whitecaps(waves && (spectrum || interactions) ? whitecaps : 0)
                .waterGeometry(waves ? geometry : 0)
                .cascades(waves && waterfalls).spray(waves && (waterfalls || interactions) && spray).mist(waves && waterfalls && mist)
                .perceptualDisplay(perceptual).highlights(CameraFrame.lightLook ? rolloff : 0);
        if (Film.coating != null) env.snowCoating(Film.coating);
        else if (powder && snow.active() && (field == null ? here == PrecipitationField.SNOW : climate.hasSnow()))
            env.snowCoating(snow.coating());
        if (Film.volumes != null) env.fogVolumes(FogVolume.parse(Film.volumes, ox, oz));
        if (Film.bubbles != null || Film.bubbleVolumes != null || fallBubbles > 0 || wakeBubbles > 0) {
            var air = Film.bubbles != null ? Film.bubbles : new BubbleField(fallBubbles, wakeBubbles);
            if (Film.bubbleVolumes != null) air = air.withVolumes(FogVolume.parse(Film.bubbleVolumes, ox, oz));
            env.bubbles(air);
        }
        if (Film.layer != null) env.heightFog(Film.layer);
        else if (fogDensity > 0) env.heightFog(new HeightFog(fogDensity, fogBase, fogScale, fogG));
        if (clouds && cloudIce >= 0) env.cloudIce(cloudIce);
        else env.cloudRadius(clouds ? cloudRadius : 0);
        if (flash) addLightning(env,world,eye,ox,oz);
        if (interactions && waves) {
            var pressure = hull.at(now,tick,ox,oz);
            if (pressure != null) env.hull(pressure);
        }
        if (interactions && waves) for (Impact e:impacts) {
            float strength=e.strength;
            // Closely spaced entries can fill the frame's bounded list before an
            // impact has naturally decayed. Fade it before the next eviction.
            if (impacts.size()==Environment.MAX_IMPACTS && e==impacts.getFirst()) {
                float t=Math.clamp((now-lastImpact+tick)/3f,0,1);
                strength*=1-t*t*(3-2*t);
            }
            env.impact((float)(e.x-ox),(float)e.y,(float)(e.z-oz),(now-e.tick+tick)*.05f,strength);
        }
        var frame = GraphicsBridge.hasProviders() ? new SpectralExtension.Frame(
                world.getRegistryKey().getValue().toString(), now, tick, ox + camera[0], camera[1], oz + camera[2],
                ox, oz, rain, thunder, camera[19] > 0, reference) : null;
        // Integrate the velocity after all providers have edited it.
        // A frozen QA clock deliberately selects a reproducible position.
        float[] result = GraphicsBridge.apply(frame, env.snapshot(), world);
        if (CameraFrame.qaTime < 0) result = drift.apply(time, result);
        if (hideFlash) {
            result[34] = 0;
            result[61] = 0;
        }
        if (reference) environment.freeze(camera, result, controls, ox, oz);
        return result;
    }

    private static void addLightning(Environment env,ClientWorld world,Camera eye,double ox,double oz) {
        // Preserve the game's event timing. The seed is stable across
        // frames of one stroke and changes on the next discharge.
        LightningEntity active=null;
        double best=256.0*256.0;
        for (Entity e:world.getEntities()) if (e instanceof LightningEntity bolt && bolt.isAlive()) {
            double d=bolt.squaredDistanceTo(eye.getPos());
            if (d<best) { active=bolt; best=d; }
        }
        if (active==null) return;
        float y=(float)active.getY();
        env.lightning((float)(active.getX()-ox),y,(float)(active.getZ()-oz),
                Math.max(y+48,base+thickness*.36f),1600,Long.hashCode(active.seed));
    }

    private static double surface(ClientWorld world,Entity e) {
        BlockPos pos=BlockPos.ofFloored(e.getX(),e.getY()-.05,e.getZ());
        if (!world.getFluidState(pos).isIn(FluidTags.WATER)) {
            pos=pos.up();
            if (!world.getFluidState(pos).isIn(FluidTags.WATER)) return Double.NaN;
        }
        for (int i=0;i<3 && world.getFluidState(pos.up()).isIn(FluidTags.WATER);i++) pos=pos.up();
        if (world.getFluidState(pos.up()).isIn(FluidTags.WATER)) return Double.NaN;
        double y=pos.getY()+world.getFluidState(pos).getHeight(world,pos);
        if (e.getY()>y+.18 || Math.max(e.prevY,e.getY()+e.getHeight())<y-.05) return Double.NaN;
        if (e.isSubmergedInWater() && e.prevY<y-.1) return Double.NaN;
        return y;
    }

    private void addImpact(Entity e,double y,long tick,double strength) {
        if (impacts.size() == Environment.MAX_IMPACTS) impacts.removeFirst();
        impacts.addLast(new Impact(e.getX(),y,e.getZ(),tick,(float)strength));
        lastImpact=tick;
        lastSource=e.getId();
    }

    // Entity.onSwimmingStart emits several particles in one call.
    // Reserve just one event for this body. Leave the game in charge
    // outside the local pool or when we cannot determine its surface.
    boolean waterEntry(Entity e) {
        if (!interactions || !waves || !spray || e.isSpectator() ||
                !(e.getWorld() instanceof ClientWorld world) || !environment.belongsTo(world)) return false;
        long now=world.getTime();
        if (now==lastImpact && e.getId()==lastSource) return true;
        if (now-lastImpact<3 || e.squaredDistanceTo(MinecraftClient.getInstance().gameRenderer.getCamera().getPos())>24*24)
            return false;
        double y=surface(world,e);
        if (!Double.isFinite(y)) return false;
        double speed=Math.max(e.getVelocity().length(),Math.abs(e.getY()-e.prevY));
        if (!Double.isFinite(speed)) return false;
        addImpact(e,y,now,Math.clamp(speed*(3.2+4*e.getWidth()),.35,2.5));
        return true;
    }

    private void sampleWater(ClientWorld world, Camera eye, long now) {
        // Track one nearby moving hull continuously. Use the bounded
        // impulse channel for independent splashes and vertical entries.
        boolean splash = now-lastImpact >= 3;
        Entity best = null;
        BoatEntity boat = null;
        double bestScore = 0, strength = 0, level = 0, hullScore = 0, hullLevel = 0;
        for (Entity e : world.getEntities()) {
            boolean vessel = e instanceof BoatEntity;
            if ((!vessel && (!splash || !e.isTouchingWater())) || e.isSpectator() || !e.isAlive()) continue;
            double d2 = e.squaredDistanceTo(eye.getPos());
            if (d2 > 24*24) continue;
            double dx=e.getX()-e.prevX, dy=e.getY()-e.prevY, dz=e.getZ()-e.prevZ;
            double motion = dx*dx+dz*dz;
            double speed = Math.sqrt(motion+3*dy*dy);
            boolean tracked = vessel && hull.follows(e.getId(),now);
            if ((!tracked && speed < (vessel ? .00125 : .012)) || speed > 2) continue;
            // Track the surface, not the entity's feet. This also admits
            // the first impact of a diving entity but rejects submerged
            // movement, boats resting on land and neighbouring lava.
            double y=surface(world,e);
            if (!Double.isFinite(y)) continue;
            if (vessel) {
                if (motion <= .36) {
                    // Mild hysteresis prevents two close boats repeatedly
                    // stealing the track. A stopped hull yields to motion.
                    double score = (tracked ? 1.4 : 1.0) * (motion > 1.5625e-6 ? 1 : .001)/(4+d2);
                    if (score > hullScore) {
                        boat = (BoatEntity)e;
                        hullScore = score;
                        hullLevel = y;
                    }
                }
                if (!splash || dy > -.12) continue;
                speed = Math.abs(dy);
            }
            double impulse = Math.min(2.5, speed*(3.2+4*e.getWidth()));
            double score = impulse/(4+d2);
            if (score > bestScore) { best=e; bestScore=score; strength=impulse; level=y; }
        }
        if (boat != null) hull.record(boat.getId(),now,boat.prevX,boat.prevZ,boat.getX(),boat.getZ(),hullLevel);
        if (best != null) addImpact(best,level,now,strength);
    }
}
