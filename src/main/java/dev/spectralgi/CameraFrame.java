package dev.spectralgi;

import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

/** Reconstructs the actual raster frustum, including sprint FOV, camera roll and view bob. */
final class CameraFrame {
    private final Matrix4f inverse = new Matrix4f();
    private final Vector4f eye = new Vector4f();
    private final Vector3f center = new Vector3f(), right = new Vector3f(), up = new Vector3f();
    private final float[] result = new float[32];
    private int calls;
    static final float qaTime = Boolean.getBoolean("spectralgi.qa") || System.getProperty("spectralgi.qaPromo") != null
            ? Settings.number("qaTime", -1, -1, 86400) : -1;
    // Exposure compensation in EV, a fixed exposure multiplier (0 = automatic eye
    // adaptation), the minimum ambient floor and the optional HDRI gain/rotation.
    static float ev = Settings.number("exposure", 0, -8, 8);
    static float manual = Settings.number("manualExposure", 0, 0, 4096);
    static final float DEFAULT_AMBIENT = Settings.number("ambient", .00016f, 0, .25f);
    static volatile float ambient = DEFAULT_AMBIENT;
    // Light look (Look, post.cu): bloom of strong light and the night look of weak light, a display post-process.
    static volatile boolean lightLook = Settings.flag("lightLook", true);
    static final float DEFAULT_AERIAL = .07f;
    static volatile float aerialStrength = Settings.number("aerialStrength", DEFAULT_AERIAL, 0, .4f);
    private static final float lookBloom = Settings.number("lookBloom", Look.BLOOM, 0, 4);
    private static final float lookNight = Settings.number("lookNight", Look.NIGHT, 0, 1);
    private static final float hdriGain = Settings.number("hdriIntensity", 1, 0, 64);
    private static final float hdriTurn = (float)Math.toRadians(Settings.number("hdriRotation", 0, -360, 360));
    // Air haze scattering coefficient per block (0 = clear air, e.g. .002 for visible god rays).
    static float haze = Settings.number("haze", 0, 0, .05f);
    // Distance tiers: beyond Scene.NEAR sections paths keep at most this many scattering vertices.
    static volatile int farBounces = Settings.integer("farBounces", 3, 1, 12);

    static LiveDisplay display(float daylight, LiveDisplay.Fog fog) {
        return new LiveDisplay(lightLook ? lookBloom : 0, lightLook ? lookNight : 0, daylight, fog);
    }

    static SceneSnapshot.LiveTiers liveTiers() {
        return new SceneSnapshot.LiveTiers(Scene.tierDistance(), farBounces,
                Scene.coverageBand(), Math.max(48, Scene.lightRange()));
    }

    private double originX, originZ;
    double originX() { return originX; }
    double originZ() { return originZ; }
    private boolean originSet;
    private final WeatherState weather = new WeatherState();
    private Vec3d sky = new Vec3d(.4, .6, .95);

    boolean waterEntry(net.minecraft.entity.Entity body) { return weather.waterEntry(body); }

    static void lockExposure() {
        if (manual > 0) manual = 0;
        else if (SpectralClient.lastExposure() > 0) manual = SpectralClient.lastExposure();
        Settings.put("manualExposure", manual);
    }

    static void stepExposure(boolean down) {
        float next = ev + (down ? -.25f : .25f);
        next = next > 2 ? -2 : next < -2 ? 2 : next;
        if (manual > 0) {
            // A locked value already includes the EV at lock time.
            manual = Math.clamp(manual * (float)Math.pow(2, next - ev), .0001f, 4096);
            Settings.put("manualExposure", manual);
        }
        ev = next;
        Settings.put("exposure", ev);
    }

    float[] read(Camera cam, ClientWorld world, Matrix4f view, Matrix4f projection, float tick) {
        // The first world-load pass can have a singular projection before the FOV is known.
        // Leave that single frame to vanilla. Never move the origin, freeze or publish an invalid lens.
        inverse.set(projection).mul(view).invert();
        if (!inverse.isFinite()) return null;
        eye.set(0, 0, 1, 0).mul(inverse);
        if (Math.abs(eye.w) < 1e-9f) return null;
        eye.div(eye.w);
        inverse.transformProject(center.set(0, 0, -1));
        inverse.transformProject(right.set(1, 0, -1)).sub(center);
        inverse.transformProject(up.set(0, 1, -1)).sub(center);
        center.sub(eye.x, eye.y, eye.z);
        float vlen = up.length(), flen = center.length();
        if (!eye.isFinite() || !center.isFinite() || !up.isFinite() || !right.isFinite()
                || !(vlen > 1e-7f && flen > 1e-7f && right.lengthSquared() > 1e-14f)) return null;
        long now = world.getTime();
        if (weather.enter(world, now)) {
            calls = 0; // refresh the dimension's sky colour on this very frame
            originSet = false;
        }
        Vec3d pos = cam.getPos();
        // Floating origin: positions go to the GPU relative to a 1024-block-aligned origin near the
        // camera (re-centred past 1536 blocks), so far worlds keep float precision and ray offsets.
        double wx = pos.x + eye.x, wz = pos.z + eye.z;
        if (!originSet || Math.abs(wx - originX) > 1536 || Math.abs(wz - originZ) > 1536) {
            originX = Math.round(wx / 1024) * 1024.0;
            originZ = Math.round(wz / 1024) * 1024.0;
            originSet = true;
            NativeBridge.origin(originX, originZ);
        }
        result[0] = (float)(wx - originX); result[1] = (float)(pos.y + eye.y); result[2] = (float)(wz - originZ);
        result[12] = vlen / flen; result[13] = right.length() / vlen;
        vector(3, center.normalize()); vector(6, right.normalize()); vector(9, up.normalize());
        float angle = world.getSkyAngleRadians(tick);
        float up = (float)Math.cos(angle);
        // Sun path tilted towards the south (+z) by sunTilt degrees (rotation about the east-west axis, as shader packs'
        // sunPathRotation): vanilla's sun crosses the zenith, so noon light came straight down - flat tops, unlit sides,
        // no visible shadows. Sunrise and sunset stay due east / west; the day length is unchanged.
        float tilt = skyTiltRadians(world);
        result[14] = -(float)Math.sin(angle); result[15] = up * (float)Math.cos(tilt); result[16] = up * (float)Math.sin(tilt);
        float rain = world.getRainGradient(tick);
        boolean skyLight = world.getDimension().hasSkyLight();
        result[17] = skyLight ? Math.clamp(up * 5, 0, 1) * (1 - .86f * rain) : 0;
        // Moonlight follows the lunar phase; a new moon still leaves faint skyglow.
        result[24] = skyLight ? Math.clamp(-up * 5, 0, 1) * (.15f + .85f * world.getMoonSize()) * (1 - .86f * rain) : 0;
        result[25] = rain;
        result[26] = ev;
        result[27] = manual;
        result[28] = ambient;
        result[29] = hdriGain;
        result[30] = hdriTurn;
        result[31] = haze;
        result[18] = (now % 1_728_000L + tick) * .05f;
        if (qaTime >= 0) result[18] = qaTime;
        result[19] = cam.getSubmersionType() == CameraSubmersionType.WATER ? 1 : 0;
        if ((calls++ & 7) == 0) sky = world.getSkyColor(pos, tick);
        result[20] = linear(sky.x); result[21] = linear(sky.y); result[22] = linear(sky.z);
        result[23] = Scene.coverageRadius();
        liveTiers().apply();
        float[] extended = weather.apply(result, cam, world, tick, originX, originZ, SpectralClient.reference);
        Scene.horizon.camera(extended);
        return extended;
    }

    /** Sun path tilt in degrees (config sunTilt, -Dspectralgi.sunTilt; 0 = vanilla's path through the zenith). */
    static volatile float sunTilt = Settings.number("sunTilt", 30, -60, 60);
    /** Tilt of the celestial sphere for the traced sun and vanilla's sky (WorldMixin); overworld-like skies only. */
    static float skyTiltRadians(ClientWorld world) {
        return world != null && world.getDimension().hasSkyLight() ? (float)Math.toRadians(sunTilt) : 0;
    }

    private static float linear(double x) { return (float)(x <= .04045 ? x / 12.92 : Math.pow((x + .055)/1.055, 2.4)); }
    private void vector(int i, Vector3f v) { result[i] = v.x; result[i + 1] = v.y; result[i + 2] = v.z; }
}
