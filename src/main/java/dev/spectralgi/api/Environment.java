package dev.spectralgi.api;

import java.util.Arrays;
import java.util.List;

import static dev.spectralgi.api.WeatherLayout.*;

/**
 * A game-independent, per-frame description of the sky and water. Values use blocks, seconds,
 * radians and linear colour. Editing this object does not mutate the supplied camera or a live world.
 * The snapshot can be rendered directly through NativeBridge or stored in SceneSnapshot.camera.
 */
public final class Environment {
    public static final int FLOATS = 128, MAX_IMPACTS = 8;
    // The upper four exact bits of the feature float store the lunar profile
    // and one of Minecraft's eight phases. Leave them clear in legacy captures.
    private static final int LUNAR_PROFILE = 1 << 20, MOON_SHIFT = 21;
    private static final int PERCEPTUAL_DISPLAY = 262144, STELLAR_SKY = 524288;
    private static final int WAVE_SPECTRUM = 16384, LANDSCAPE = 32768, ROUGH_DIFFUSE = 65536, NATURAL_WATER = 131072;
    private static final int SKY = 1, CLOUDS = 2, WAVES = 4, WET = 8, FALLING = 16, IMPULSES = 32, CASCADES = 256, SPRAY = 512;
    private static final int DISPLACE = 64, FINE = 128, MIST = 1024, RAIN_BOWS = 2048, ROUGH_SOLIDS = 4096, AERIAL = 8192;
    private static final int WHITECAPS = FLOATS + 3, DROPLETS = FLOATS + 4;
    // A single phase profile at equal extinction. Positive values are
    // liquid radii. The interval [-3,-2] selects hexagonal ice prisms.
    private static final float ICE_PROFILE = -2;
    private static final int OFFSET = FLOATS + 5, OFFSET_X = OFFSET + 1, OFFSET_Z = OFFSET + 3;
    private static final int CONVECTION = OFFSET_Z + 2, HULL = CONVECTION + 1;
    private static final int HULL_END = HULL + 5 + 2 * HullTrack.MAX_POINTS;
    private static final double LIMIT = 1e10;
    public static final int MAX_GRAPHICS_FLOATS = 8192 - FLOATS;
    public static final int MAX_CAMERA = MAX_END + MAX_GRAPHICS_FLOATS;
    private float[] values;

    /** Index immediately following the environment, even with an attached
     * graphics pack. An unextended short camera returns its own length. */
    public static int parameterCount(float[] camera) {
        if (camera.length <= FLOATS) return camera.length;
        if (camera[FLOATS] != TAG) return FLOATS;
        int end = WeatherLayout.validate(camera);
        float foam = camera[WHITECAPS];
        if (!(foam >= 0 && foam <= 3)) throw new IllegalArgumentException("Invalid whitecap strength");
        float phase = camera[DROPLETS];
        if (!(phase <= ICE_PROFILE && phase >= ICE_PROFILE - 1)) checkCloudRadius(phase);
        if (camera[OFFSET] != 0 && camera[OFFSET] != 1)
            throw new IllegalArgumentException("Invalid wind displacement tag");
        if (camera[OFFSET] == 1) {
            checkOffset(camera, OFFSET_X);
            checkOffset(camera, OFFSET_Z);
        } else {
            for (int i = OFFSET_X; i < CONVECTION; i++)
                if (camera[i] != 0) throw new IllegalArgumentException("Inactive wind offset");
        }
        if (camera[CONVECTION] != 0 && camera[CONVECTION] != 1)
            throw new IllegalArgumentException("Invalid cloud evolution");
        HullTrack.validate(camera, HULL, FIELD);
        return end;
    }

    private void extend() {
        if (parameterCount(values) > FLOATS) return;
        float[] out = Arrays.copyOf(values, values.length + EXTRA);
        System.arraycopy(values, FLOATS, out, FLOATS + EXTRA, values.length - FLOATS);
        Arrays.fill(out, FLOATS, FLOATS + EXTRA, 0);
        out[FLOATS] = TAG;
        out[FLOATS + 1] = VERSION;
        out[FLOATS + 2] = EXTRA;
        values = out;
    }

    private Environment(float[] camera) {
        if (camera.length < 32) throw new IllegalArgumentException("Expected a complete camera block");
        int fields = parameterCount(camera);
        if (camera.length - fields > MAX_GRAPHICS_FLOATS)
            throw new IllegalArgumentException("Camera extension too large");
        values = Arrays.copyOf(camera, Math.max(FLOATS, camera.length));
        if (camera.length == 32) {
            wind(.42f, 4f);
            values[38] = 1;
            values[40] = .43f;
            values[41] = 192;
            values[42] = 62;
            values[43] = 2.2f;
            values[45] = values[46] = values[47] = 1;
        }
    }

    public static Environment from(float[] camera) { return new Environment(camera); }
    private static float clamp(float v, float lo, float hi) {
        if (!Float.isFinite(v)) throw new IllegalArgumentException("Nonfinite environment value");
        return Math.clamp(v, lo, hi);
    }
    private Environment enable(int bit, boolean enabled) {
        int flags = (int)values[32];
        values[32] = enabled ? flags | bit : flags & ~bit;
        return this;
    }

    /** Set the world-space direction towards the sun and the two independent disc strengths. */
    public Environment sun(float x, float y, float z, float daylight, float moon) {
        double length = Math.sqrt((double)x*x + (double)y*y + (double)z*z);
        if (!Double.isFinite(length) || length < 1e-8) throw new IllegalArgumentException("Invalid sun direction");
        values[14] = (float)(x / length);
        values[15] = (float)(y / length);
        values[16] = (float)(z / length);
        values[17] = clamp(daylight, 0, 1);
        values[24] = clamp(moon, 0, 1);
        return this;
    }

    /**
     * Select the physical sky's lunar disc. The order is the same as in Minecraft,
     * from 0 (full) through 2 (last quarter), 4 (new), 6 (first quarter) to 7.
     * The strength passed to sun() controls the total beam at each phase.
     * A new moon contributes no direct beam. Pass -1 for the uniform legacy disc.
     */
    public Environment moonPhase(int phase) {
        if (phase < -1 || phase > 7) throw new IllegalArgumentException("Invalid moon phase " + phase);
        int flags = (int)values[32] & (LUNAR_PROFILE - 1);
        if (phase >= 0) flags |= LUNAR_PROFILE | (phase << MOON_SHIFT);
        values[32] = flags;
        return this;
    }

    /** The selected lunar phase, or -1 for a uniform disc. */
    public int moonPhase() { return moonPhase(values); }

    /** Phase of a captured camera, or -1 if it has no lunar profile. */
    public static int moonPhase(float[] camera) {
        if (camera == null || camera.length <= 32) return -1;
        int flags = (int)camera[32];
        return (flags & LUNAR_PROFILE) == 0 ? -1 : (flags >>> MOON_SHIFT) & 7;
    }

    /** Original cone, 2 acos(1 - 1.03e-5) in degrees. */
    public static final float LEGACY_MOON_DIAMETER = .5200997f;

    /** A mid-sized disc for a fresh game configuration. Recorded cameras retain their cone. */
    public static final float GAME_MOON_DIAMETER = 3.2f;

    /** Matches the width of the bright portion of the vanilla full-moon sprite. */
    public static final float VANILLA_MOON_DIAMETER = 5.72f;
    /** Typical angular diameter seen from Earth. */
    public static final float EARTH_MOON_DIAMETER = .52f;
    public static final float MAX_MOON_DIAMETER = 6.5f;

    /** Set angular diameter in degrees (0.1 to 6.5). The incident beam
     * power stays fixed. Reflections, penumbrae, the phase texture,
     * star occultation and light sampling all use the same disc. */
    public Environment moonDiameter(float degrees) {
        checkDiameter(degrees);
        float encoded = degrees == LEGACY_MOON_DIAMETER ? 0 : degrees;
        if (encoded == diameter(values)) return this;
        extend();
        values = WeatherLayout.replace(values, hasPrecipitationField(values), heightFog(), snowCoating(),
                encoded, bubbles(), fogVolumes());
        return this;
    }

    public float moonDiameter() { return moonDiameter(values); }

    /** Angular diameter in degrees. An unextended capture keeps the original cone. */
    public static float moonDiameter(float[] camera) {
        return camera != null && recorded(camera, LUNAR_SIZE) ? diameter(camera) : LEGACY_MOON_DIAMETER;
    }

    /** Use scene intensity as well as display brightness for night colour.
     * Applies during development only. Old captures keep the original response. */
    public Environment darkAdaptation(boolean enabled) {
        if (darkAdaptation() == enabled) return this;
        extend();
        values[FLOATS + 1] += enabled ? DARK_ADAPTATION : -DARK_ADAPTATION;
        return this;
    }

    public boolean darkAdaptation() { return recorded(values, DARK_ADAPTATION); }

    /** Develop high-sun daylight with a neutral gray card. Applied to
     * display and PNG before the post program. The signed film is unchanged.
     * Low sun, custom illumination and custom sensors keep their own color. */
    public Environment daylightBalance(boolean enabled) {
        if (daylightBalance() == enabled) return this;
        extend();
        values[FLOATS + 1] += enabled ? DAYLIGHT_BALANCE : -DAYLIGHT_BALANCE;
        return this;
    }

    public boolean daylightBalance() { return recorded(values, DAYLIGHT_BALANCE); }

    /** Positive fixed exposure overrides the meter. Zero selects auto exposure with EV compensation. */
    public Environment exposure(float ev, float fixed) {
        values[26] = clamp(ev, -8, 8);
        values[27] = clamp(fixed, 0, 4096);
        return this;
    }

    /** Apply clear-air extinction and in-scattering up to the camera's first event.
     * Requires the physical sky. A custom sky or separate haze model owns its own light. */
    public Environment aerialPerspective(boolean enabled) { return enable(AERIAL,enabled); }

    /** Set the distance in metres to the edge of a captured landscape. The 24 samples run
     * from +X towards +Z in 15 degree steps. Distances are horizontal even above the clouds.
     * A surface fades into the environment over the last 18 percent of the available terrain.
     * Pass no ranges to disable the transition. */
    public Environment landscape(float... metres) {
        if (metres.length == 0) return enable(LANDSCAPE, false);
        if (metres.length != 24) throw new IllegalArgumentException("Expected 24 horizon distances");
        float least = 65536;
        for (float distance : metres) {
            if (!Float.isFinite(distance) || distance < 1 || distance > 65536)
                throw new IllegalArgumentException("Invalid horizon distance");
            least = Math.min(least, distance);
        }
        values[52] = least;
        System.arraycopy(metres, 0, values, 104, metres.length);
        return enable(LANDSCAPE, true);
    }

    /** Linear reflectance of unresolved terrain below the horizon. The
     *  atmospheric solver shades a distant Lambertian surface. Three
     *  zeros select the legacy darkened horizon environment. */
    public Environment ground(float red, float green, float blue) {
        values[53] = clamp(red, 0, 1);
        values[54] = clamp(green, 0, 1);
        values[55] = clamp(blue, 0, 1);
        return this;
    }

    public Environment haze(float extinction) {
        values[31] = clamp(extinction, 0, .1f);
        return this;
    }

    /** Wind direction in the XZ plane measured from +X toward +Z. */
    public Environment wind(float radians, float speed) {
        values[36] = clamp(radians, -1000, 1000);
        values[37] = clamp(speed, 0, 28);
        return this;
    }

    /** Accumulated drift along the current wind in blocks. Replaces a vector displacement. */
    public Environment cloudTravel(float distance) {
        values[48] = clamp(distance, -1e8f, 1e8f);
        values[49] = 1;
        if (values.length > FLOATS && values[FLOATS] == TAG) Arrays.fill(values, OFFSET, OFFSET_Z + 2, 0);
        return this;
    }

    /** Absolute horizontal displacement of the weather field in blocks. This keeps accumulated
     * drift fixed when the wind turns. Use WindTrack to integrate a changing wind over time. */
    public Environment cloudDisplacement(double x, double z) {
        if (!(Math.abs(x) <= LIMIT && Math.abs(z) <= LIMIT))
            throw new IllegalArgumentException("Wind displacement outside range");
        extend();
        values[48] = 0;
        values[49] = 1;
        values[OFFSET] = 1;
        values[OFFSET_X] = (float)x;
        values[OFFSET_X + 1] = (float)(x - values[OFFSET_X]);
        values[OFFSET_Z] = (float)z;
        values[OFFSET_Z + 1] = (float)(z - values[OFFSET_Z]);
        return this;
    }

    private static void checkOffset(float[] v, int i) {
        if (!(Math.abs(v[i + 1]) <= 512 && Math.abs((double)v[i] + v[i + 1]) <= LIMIT))
            throw new IllegalArgumentException("Invalid wind displacement");
    }
    private double displacement(int axis, double direction) {
        double offset = values.length > FLOATS && values[FLOATS] == TAG ?
                (double)values[axis] + values[axis + 1] : 0;
        return offset + direction * (values[49] > 0 ? values[48] : (double)values[18] * values[37]);
    }
    public double cloudDisplacementX() { return displacement(OFFSET_X, Math.cos(values[36])); }
    public double cloudDisplacementZ() { return displacement(OFFSET_Z, Math.sin(values[36])); }

    /** Global cloud weather. Local precipitation can be zero under cover or in a dry biome. */
    public Environment rain(float rain) {
        values[25] = clamp(rain, 0, 1);
        return this;
    }

    /** Weight of the spatial lobe on solid snow, ice, wax, mineral and LabPBR surfaces.
     *  0 keeps all reflection local, 1 uses each material's native mixture. */
    public Environment subsurface(float amount) {
        values[56] = clamp(amount, 0, 1) - 1; // zero-initialized camera blocks use the default
        return this;
    }

    /** Couple an energy-balanced, rough pigment layer to the dielectric
     * interface. On a diffusion chart the interface still reflects at
     * the entry point and only the admitted light travels. Vegetation,
     * thin transmission and metals keep their own laws. */
    public Environment roughDiffuse(boolean enabled) { return enable(ROUGH_DIFFUSE, enabled); }

    /** Use tabulated pure-water coefficients and a mixture of molecular and particle
     * scattering. Existing captures preserve their old water model until opted in. */
    public Environment naturalWater(boolean enabled) { return enable(NATURAL_WATER, enabled); }

    /** Use a wind-aligned Fourier field for waves, including distant water.
     * Requires waves() and a non-negative clock. Older captures keep the
     * analytic wave trains unless this option is set explicitly. */
    public Environment waveSpectrum(boolean enabled) { return enable(WAVE_SPECTRUM, enabled); }

    /** Strength of aerated water over moving hulls and breaking crests.
     * Wind whitecaps require waveSpectrum and waves. Hull foam depends
     * on vessel motion even in calm weather. Zero leaves the water clear. */
    public Environment whitecaps(float strength) {
        float value = clamp(strength, 0, 3);
        if (value == 0 && parameterCount(values) == FLOATS) return this;
        extend();
        values[WHITECAPS] = value;
        return this;
    }

    public float whitecaps() {
        return parameterCount(values) > FLOATS ? values[WHITECAPS] : 0;
    }

    public Environment waves(boolean enabled, float amplitude) {
        values[38] = clamp(amplitude, 0, 3);
        return enable(WAVES, enabled).interactionWaves(enabled).cascades(enabled);
    }

    /** Advect waterfall sheets and generate whitewater and outgoing pool waves.
     *  Enabled by waves(true, amplitude). Disable independently after setting waves. */
    public Environment cascades(boolean enabled) {
        return enable(CASCADES, enabled).spray(enabled).mist(enabled);
    }

    /** Enable airborne droplets from a waterfall, moving hull or local impact. Call after cascades() or waves().
     *  The captured clock and shutter control the ballistic paths and streak lengths. */
    public Environment spray(boolean enabled) {
        return enable(SPRAY, enabled);
    }

    /** Does the current frame draw airborne water from local impacts? */
    public static boolean entrySpray(float[] camera) {
        final int mask=WAVES | IMPULSES | SPRAY;
        return camera!=null && camera.length>32 && (((int)camera[32])&mask)==mask;
    }

    /** Enable local scattering from fine droplets over impact pools. Set after
     *  waves() or cascades() to override their default. Independent of spray(). */
    public Environment mist(boolean enabled) {
        return enable(MIST, enabled);
    }

    /** Near-field water mesh. Level 0 keeps the original triangles. Level 1 samples
     *  eight intervals per block within 16 blocks, level 2 sixteen within 24.
     *  Wave shading and impulse strength are independent of this choice. */
    public Environment waterGeometry(int level) {
        if (level < 0 || level > 2) throw new IllegalArgumentException("Water mesh level must be 0, 1 or 2");
        return enable(DISPLACE, level != 0).enable(FINE, level == 2);
    }

    /** Reconstruct local disturbances on the captured water surface, including reflections at banks.
     *  Call after waves() with false to use analytic rings for impacts instead. */
    public Environment interactionWaves(boolean enabled) {
        return enable(IMPULSES, enabled);
    }

    /** Apply local biome phases to airborne particles, rain impacts and
     * exposed materials. Passing null restores the uniform weather model.
     * The intensity comes from rain(), which may differ from local weather. */
    public Environment precipitationField(PrecipitationField field) {
        if (field == null && !hasPrecipitationField(values)) return this;
        resizeWeather(field != null, heightFog(), snowCoating(), bubbles(), fogVolumes());
        if (field != null) field.store(values, FIELD);
        return this;
    }

    private void resizeWeather(boolean local, HeightFog fog, SnowCoating snow,
                               BubbleField air, List<FogVolume> banks) {
        extend();
        values = WeatherLayout.replace(values, local, fog, snow, diameter(values), air, banks);
    }

    /** Set a volume for both interactive walks, stills and films.
     * Passing null or a zero density removes the recorded layer. */
    public Environment heightFog(HeightFog fog) {
        if (fog != null && fog.extinction() == 0) fog = null;
        if (fog == null && heightFog() == null) return this;
        resizeWeather(hasPrecipitationField(values), fog, snowCoating(), bubbles(), fogVolumes());
        return this;
    }

    /** Null when no height fog was recorded. */
    public HeightFog heightFog() {
        if (!recorded(values, LAYER)) return null;
        return HeightFog.read(values, WeatherLayout.layer(values));
    }

    /** Set snow on exposed ground and foliage. A narrow fringe can extend
     * under a raised eave. A recorded precipitation field confines the coating
     * to snowy regions even after the storm stops.
     * Null or zero water equivalent removes the coating. */
    public Environment snowCoating(SnowCoating coating) {
        if (coating != null && coating.waterEquivalent() == 0) coating = null;
        if (coating != null || recorded(values, SNOW))
            resizeWeather(hasPrecipitationField(values), heightFog(), coating, bubbles(), fogVolumes());
        return this;
    }

    /** Null for an uncoated scene. */
    public SnowCoating snowCoating() {
        return recorded(values, SNOW) ? SnowCoating.read(values, WeatherLayout.coating(values)) : null;
    }

    /** Set submerged air sources. Null or BubbleField.NONE clears them.
     * The airborne mist, foam coating and water chemistry are independent. */
    public Environment bubbles(BubbleField field) {
        if (field == null) field = BubbleField.NONE;
        if (field.active() || recorded(values, BUBBLES))
            resizeWeather(hasPrecipitationField(values), heightFog(), snowCoating(), field, fogVolumes());
        return this;
    }

    /** All sources, including authored volumes in scene coordinates. */
    public BubbleField bubbles() {
        return recorded(values, BUBBLES) ? BubbleField.read(values, WeatherLayout.bubbles(values)) : BubbleField.NONE;
    }

    /** Replace the authored local volumes. An empty list clears them.
     * Waterfall spray and the global height profile remain independent. */
    public Environment fogVolumes(List<FogVolume> volumes) {
        if (volumes.size() > FogVolume.LIMIT) throw new IllegalArgumentException("Too many fog volumes");
        if (!volumes.isEmpty() || recorded(values, VOLUMES))
            resizeWeather(hasPrecipitationField(values), heightFog(), snowCoating(), bubbles(), List.copyOf(volumes));
        return this;
    }

    /** An immutable copy in declaration order. */
    public List<FogVolume> fogVolumes() {
        if (!recorded(values, VOLUMES)) return List.of();
        return FogVolume.readList(values, WeatherLayout.banks(values), FLOATS + (int)values[FLOATS + 2]);
    }

    public static boolean hasPrecipitationField(float[] camera) {
        return camera.length >= FIELD + PrecipitationField.FLOATS && recorded(camera, REGION);
    }

    /** Null means the original uniform precipitation model. */
    public PrecipitationField precipitationField() {
        return hasPrecipitationField(values) ? PrecipitationField.read(values, FIELD) : null;
    }

    /** Positive precipitation is rain, negative is snow. Thunder and flash are independent [0,1] values. */
    public Environment weather(float precipitation, float thunder, float flash, float wetness) {
        values[33] = clamp(thunder, 0, 1);
        values[34] = clamp(flash, 0, 1);
        values[35] = clamp(precipitation, -1, 1);
        values[39] = clamp(wetness, 0, 1);
        return this;
    }

    public Environment precipitation(boolean visible, float amount) {
        values[47] = clamp(amount, 0, 3);
        return enable(FALLING, visible);
    }

    /**
     * Solar scattering in unresolved rain below cloud base. Requires the
     * built-in atmosphere, positive local rainfall and nonzero rainScale.
     * The falling streaks can be disabled independently for film work.
     */
    public Environment rainbows(boolean enabled) {
        return enable(RAIN_BOWS, enabled);
    }

    /** Read glass and ice smoothness from the LabPBR specular atlas.
     *  Old snapshots keep their optically smooth boundaries by default. */
    public Environment roughGlass(boolean enabled) {
        return enable(ROUGH_SOLIDS, enabled);
    }

    /** Rain motion exposure in seconds. Does not affect the path-space camera sampler. */
    public Environment shutter(float seconds) {
        values[50] = clamp(seconds, .001f, .05f);
        return this;
    }

    /** Map signed linear colours to the display at constant Oklab hue. Applied after post,
     * independently of bloom and the night look. Does not change transport or EXR files. */
    public Environment perceptualDisplay(boolean enabled) { return enable(PERCEPTUAL_DISPLAY, enabled); }

    public static boolean hasPerceptualDisplay(float[] camera) {
        return camera != null && camera.length > 32 && ((int)camera[32] & PERCEPTUAL_DISPLAY) != 0;
    }

    /** Roll off bright sources after the pack, and compress the source of the bloom pyramid.
     * Zero disables the additional shoulder. Neither setting touches raw radiance. */
    public Environment highlights(float strength) {
        values[51] = clamp(strength, 0, 1);
        return this;
    }

    /** Wet porous surfaces, puddles and wind-driven rain beads on polished windows.
     * In contact with water, ordinary diffuse beds saturate according to
     * LabPBR porosity even in dry weather. Zero porosity leaves the bed unchanged.
     * The bead field requires positive local precipitation and a nonnegative scene clock. */
    public Environment wetSurfaces(boolean enabled) { return enable(WET, enabled); }
    public Environment sky(boolean enabled, float turbidity) {
        values[43] = clamp(turbidity, 1, 12);
        return enable(SKY, enabled);
    }

    private static void checkCloudRadius(float um) {
        if (!(um == 0 || um >= 6 && um <= 14))
            throw new IllegalArgumentException("Expected 6 to 14 micrometres for liquid clouds, or zero for legacy scattering");
    }

    /** Area-weighted mean radius of liquid droplets in micrometres.
     * Zero uses the legacy analytic cloud lobes. Intermediate settings
     * mix adjacent phase profiles at equal extinction. Replaces any ice profile. */
    public Environment cloudRadius(float micrometres) {
        checkCloudRadius(micrometres);
        if (micrometres == 0 && parameterCount(values) == FLOATS) return this;
        extend();
        values[DROPLETS] = micrometres;
        return this;
    }

    /** Liquid radius, or zero for ice and legacy cloud scattering. */
    public float cloudRadius() {
        return parameterCount(values) > FLOATS ? Math.max(0, values[DROPLETS]) : 0;
    }

    /** Replace the phase of the volumetric cloud layer with ice. The
     * fraction of extinction from smooth, randomly oriented crystals is
     * in [0,1]. Zero selects rough ice. Use cloudRadius to restore liquid. */
    public Environment cloudIce(float smoothFraction) {
        if (!(smoothFraction >= 0 && smoothFraction <= 1))
            throw new IllegalArgumentException("Expected a smooth ice fraction in [0,1]");
        extend();
        values[DROPLETS] = ICE_PROFILE - smoothFraction;
        return this;
    }

    /** Smooth fraction, or -1 for liquid and legacy cloud scattering. */
    public float cloudIce() {
        return parameterCount(values) > FLOATS && values[DROPLETS] < 0 ? ICE_PROFILE - values[DROPLETS] : -1;
    }

    /** Evolve the cloud chart and lift billows with simulation time, independently
     * of horizontal wind. Disabled on captures that predate cloud evolution. */
    public Environment convection(boolean enabled) {
        if (!enabled && parameterCount(values) == FLOATS) return this;
        extend();
        values[CONVECTION] = enabled ? 1 : 0;
        return this;
    }

    public boolean convection() { return parameterCount(values) > FLOATS && values[CONVECTION] != 0; }

    public Environment clouds(boolean enabled, float coverage, float base, float thickness, float scale) {
        values[40] = clamp(coverage, 0, 1);
        values[41] = clamp(base, -256, 2048);
        values[42] = clamp(thickness, 4, 512);
        values[46] = clamp(scale, .1f, 10);
        return enable(CLOUDS, enabled);
    }

    public Environment night(float stars, float aurora) {
        values[45] = clamp(stars, 0, 8);
        values[44] = clamp(aurora, 0, 8);
        return this;
    }

    /** Use J2000 catalogue positions, visual magnitudes and B-V colours.
     * The zero-hour equator direction follows sun(). Disable to use the
     * procedural star field of existing scene recordings. */
    public Environment stellarSky(boolean enabled) { return enable(STELLAR_SKY, enabled); }

    /** A physical sky can use the built-in catalogue. A sky replacement
     * or a separate environment map may still own the camera image. */
    public static boolean hasStellarSky(float[] camera) {
        return camera != null && camera.length > 45 && ((int)camera[32] & (SKY | STELLAR_SKY)) == (SKY | STELLAR_SKY)
                && camera[45] > 0 && camera[15] < -.042f;
    }

    /**
     * One luminous channel reconstructed on both renderers. x/z follow the camera origin.
     * y and top are absolute heights. The artist-defined peak radiance is quantized to
     * [1,8191] scene units. Use zero to clear it. A separate weather() flash lights the dome.
     */
    public Environment lightning(float x, float y, float z, float top, float radiance, int seed) {
        if (radiance == 0) return clearLightning();
        if (!(radiance > 0 && top >= y + 2)) throw new IllegalArgumentException("Invalid lightning stroke");
        values[57] = clamp(x, -65536, 65536);
        values[58] = clamp(y, -65536, 65536);
        values[59] = clamp(z, -65536, 65536);
        values[60] = clamp(top, values[58] + 2, values[58] + 384);
        values[61] = clamp(radiance, 1, 8191);
        values[62] = seed & 0x7fffff;
        return this;
    }
    public Environment clearLightning() {
        Arrays.fill(values, 57, 63, 0);
        return this;
    }

    /** Reconstruct the pressure history of one boat in addition to point
     * impacts. Requires waves() and interactionWaves(true). */
    public Environment hull(HullTrack track) {
        java.util.Objects.requireNonNull(track);
        extend();
        Arrays.fill(values, HULL, HULL_END, 0);
        track.write(values, HULL);
        return this;
    }

    /** Current moving pressure history, or null when absent. */
    public HullTrack hull() {
        return parameterCount(values) == FLOATS || values[HULL] == 0 ? null : HullTrack.read(values, HULL);
    }

    public Environment clearHull() {
        if (parameterCount(values) > FLOATS) Arrays.fill(values, HULL, HULL_END, 0);
        return this;
    }

    /** Translate recorded emitters to a new floating origin. Supply the old
     * origin minus the new one. Does not move the eye, scene or wind. */
    public Environment translateEvents(float dx, float dz) {
        if (!Float.isFinite(dx) || !Float.isFinite(dz)) throw new IllegalArgumentException("Invalid origin change");
        if (recorded(values, VOLUMES))
            fogVolumes(fogVolumes().stream().map(v -> v.translated(dx, dz)).toList());
        if (recorded(values, BUBBLES)) {
            BubbleField b = bubbles();
            if (!b.volumes().isEmpty()) bubbles(new BubbleField(b.falls(), b.wake(),
                    b.volumes().stream().map(v -> v.translated(dx, dz)).toList()));
        }
        if (hasPrecipitationField(values)) PrecipitationField.translate(values, FIELD, dx, dz);
        if (values[61] > 0) {
            values[57] += dx;
            values[59] += dz;
        }
        int count = Math.clamp((int)values[63], 0, MAX_IMPACTS);
        for (int i = 0; i < count; ++i) {
            values[64 + 5*i] += dx;
            values[66 + 5*i] += dz;
        }
        if (parameterCount(values) > FLOATS) for (int i = 0; i < (int)values[HULL]; i++) {
            values[HULL + 5 + 2*i] += dx;
            values[HULL + 6 + 2*i] += dz;
        }
        return this;
    }

    /** Clear point impacts. A moving pressure history has its own clearHull(). */
    public Environment clearImpacts() {
        Arrays.fill(values, 63, 64 + MAX_IMPACTS * 5, 0);
        return this;
    }

    /** A disturbance on a water surface. Use the same floating origin as the camera.
     * Keep the most recent eight impacts. The age is frozen into each exported frame. */
    public Environment impact(float x, float y, float z, float age, float strength) {
        int count = Math.clamp((int)values[63], 0, MAX_IMPACTS);
        if (count == MAX_IMPACTS) {
            System.arraycopy(values, 69, values, 64, 5 * (MAX_IMPACTS - 1));
            --count;
        }
        int i = 64 + count * 5;
        values[i] = clamp(x, -65536, 65536);
        values[i+1] = clamp(y, -65536, 65536);
        values[i+2] = clamp(z, -65536, 65536);
        values[i+3] = clamp(age, 0, 3);
        values[i+4] = clamp(strength, 0, 3);
        values[63] = count+1;
        return this;
    }

    public float[] snapshot() { return values.clone(); }
}
