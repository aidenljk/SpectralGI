package dev.spectralgi;

import dev.spectralgi.api.Environment;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.MinecraftClient;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import static org.lwjgl.opengl.GL33C.*;

/** The subset of OptiFine's common uniforms backed by our camera and world.
 * Reuse storage across passes and frames. A still has no previous frame. */
final class PostUniforms {
    private final long start = System.nanoTime();
    private long last = start;
    private final Map<String, float[]> values = new HashMap<>();
    private final float[] mat3 = new float[9];
    private final Matrix4f view = new Matrix4f(), projection = new Matrix4f(), inverse = new Matrix4f();
    private final Matrix4f previousView = new Matrix4f(), previousProjection = new Matrix4f();
    private final Matrix4f identity = new Matrix4f();
    private final Vector3f previousCamera = new Vector3f();
    private final Vector4f sun = new Vector4f(), up = new Vector4f();
    private float eyeLight = 15, eyeSky = 15;

    private void put(String name, float x) { put(name, x, 0, 0, 1); }
    private void put(String name, float x, float y) { put(name, x, y, 0, 1); }
    private void put(String name, float x, float y, float z) { put(name, x, y, z, 1); }

    private void put(String name, float x, float y, float z, float w) {
        float[] v = values.computeIfAbsent(name, k -> new float[4]);
        v[0] = x; v[1] = y; v[2] = z; v[3] = w;
    }

    private void put(String name, Matrix4f matrix) {
        matrix.get(values.computeIfAbsent(name, k -> new float[16]));
    }

    void apply(Map<String, int[]> uniforms) {
        for (var e : uniforms.entrySet()) {
            float[] v = values.get(e.getKey());
            if (v == null) continue;
            int loc = e.getValue()[0], type = e.getValue()[1];
            switch (type) {
                case GL_FLOAT -> glUniform1f(loc, v[0]);
                case GL_INT, GL_BOOL -> glUniform1i(loc, Math.round(v[0]));
                case GL_FLOAT_VEC2 -> glUniform2f(loc, v[0], v[1]);
                case GL_INT_VEC2 -> glUniform2i(loc, Math.round(v[0]), Math.round(v[1]));
                case GL_FLOAT_VEC3 -> glUniform3f(loc, v[0], v[1], v[2]);
                case GL_INT_VEC3 -> glUniform3i(loc, Math.round(v[0]), Math.round(v[1]), Math.round(v[2]));
                case GL_FLOAT_VEC4 -> glUniform4f(loc, v[0], v[1], v[2], v[3]);
                case GL_INT_VEC4 -> glUniform4i(loc, Math.round(v[0]), Math.round(v[1]), Math.round(v[2]), Math.round(v[3]));
                case GL_FLOAT_MAT4 -> { if (v.length == 16) glUniformMatrix4fv(loc, false, v); }
                case GL_FLOAT_MAT3 -> {
                    if (v.length == 16) {
                        for (int col = 0; col < 3; ++col) System.arraycopy(v, col * 4, mat3, col * 3, 3);
                        glUniformMatrix3fv(loc, false, mat3);
                    }
                }
                default -> {}
            }
        }
    }

    void prepare(int w, int h, float[] camera, float center, int frame) {
        boolean still = camera != null;
        MinecraftClient client = still ? null : MinecraftClient.getInstance();
        boolean hasWorld = client != null && client.world != null && client.gameRenderer != null;
        if (!still && !hasWorld) for (float[] v : values.values()) java.util.Arrays.fill(v, 0);
        long now = System.nanoTime();
        float dt = still ? 0 : Math.min(1f, (now - last) * 1e-9f);
        last = now;
        put("viewWidth", w); put("viewHeight", h); put("aspectRatio", (float) w / h);
        put("frameTimeCounter", still ? Math.max(0f, camera[18]) : (float) (((now - start) * 1e-9) % 3600.0));
        put("frameTime", dt); put("frameCounter", frame % 720720);
        put("centerDepthSmooth", center);

        if (still) {
            // Camera axes as rows, with the third row pointing towards the viewer.
            float[] c = camera;
            view.set(c[6], c[9], -c[3], 0, c[7], c[10], -c[4], 0, c[8], c[11], -c[5], 0, 0, 0, 0, 1);
            projection.setPerspective(2f * (float) Math.atan(c[12]), c[13] > 0 ? c[13] : (float) w / h,
                    PostFrame.NEAR, PostFrame.FAR);
        } else {
            view.set(SpectralClient.lastView);
            projection.set(SpectralClient.lastProjection);
        }
        float m22 = projection.m22(), m32 = projection.m32();
        put("near", Math.abs(m22 - 1) > 1e-6f ? Math.abs(m32 / (m22 - 1)) : .05f);
        put("far", Math.abs(m22 + 1) > 1e-6f ? Math.abs(m32 / (m22 + 1)) : 1000f);
        put("gbufferModelView", view); put("gbufferModelViewInverse", view.invert(inverse));
        put("gbufferProjection", projection); put("gbufferProjectionInverse", projection.invert(inverse));
        put("gbufferPreviousModelView", still || frame == 0 ? view : previousView);
        put("gbufferPreviousProjection", still || frame == 0 ? projection : previousProjection);
        put("shadowModelView", identity); put("shadowModelViewInverse", identity);
        put("shadowProjection", identity); put("shadowProjectionInverse", identity);
        if (still) {
            captured(camera);
        } else {
            if (hasWorld) live(client, dt, frame == 0);
            previousView.set(view); previousProjection.set(projection);
        }
    }

    private void sunlight(float angle, float x, float y, float z) {
        float sunAngle = angle < .75f ? angle + .25f : angle - .75f;
        put("sunAngle", sunAngle); put("shadowAngle", sunAngle > .5f ? sunAngle - .5f : sunAngle);
        view.transform(sun.set(100 * x, 100 * y, 100 * z, 0));
        view.transform(up.set(0, 100, 0, 0));
        put("sunPosition", sun.x, sun.y, sun.z); put("moonPosition", -sun.x, -sun.y, -sun.z);
        float sign = y >= 0 ? 1 : -1;
        put("shadowLightPosition", sign * sun.x, sign * sun.y, sign * sun.z);
        put("upPosition", up.x, up.y, up.z);
    }

    private void fog(float r, float g, float b, float a, float from, float to) {
        put("fogColor", r, g, b); put("fogStart", from); put("fogEnd", to);
        put("sgi_Fog.color", r, g, b, a); put("sgi_Fog.start", from); put("sgi_Fog.end", to);
        put("sgi_Fog.density", 1); put("sgi_Fog.scale", to > from ? 1 / (to - from) : 0);
    }

    private static float encode(float linear) {
        float c = Math.clamp(linear, 0f, 1f);
        return c <= .0031308f ? c * 12.92f : 1.055f * (float) Math.pow(c, 1 / 2.4) - .055f;
    }

    private void captured(float[] c) {
        float cosA = Math.copySign((float) Math.hypot(c[15], c[16]), c[15]);
        float angle = (float) (Math.atan2(-c[14], cosA) / (2 * Math.PI));
        angle -= (float) Math.floor(angle);
        sunlight(angle, c[14], c[15], c[16]);
        put("worldTime", Math.floorMod(Math.round(angle * 24000f) + 6000, 24000)); put("worldDay", 0);
        put("moonPhase", Math.max(0, Environment.moonPhase(c)));
        put("moonDiameter", Environment.moonDiameter(c));
        put("rainStrength", c[25]); put("wetness", c.length > 39 ? c[39] : c[25]);
        put("thunderStrength", c.length > 33 ? c[33] : 0);
        put("cameraPosition", c[0], c[1], c[2]); put("previousCameraPosition", c[0], c[1], c[2]);
        put("eyeAltitude", c[1]);
        // The path tracer has already integrated absorption along the water segment.
        put("isEyeInWater", 0);
        float sky = c[19] > .5f ? 8 : 15;
        put("eyeBrightness", 0, sky * 16); put("eyeBrightnessSmooth", 0, sky * 16);
        put("screenBrightness", .5f); put("nightVision", 0); put("blindness", 0); put("hideGUI", 1);
        float r = encode(c[20]), g = encode(c[21]), b = encode(c[22]);
        put("skyColor", r, g, b);
        fog(r, g, b, 1, PostFrame.FAR * .75f, PostFrame.FAR);
    }

    private void live(MinecraftClient client, float dt, boolean first) {
        var camera = client.gameRenderer.getCamera();
        var pos = camera.getPos();
        float x = (float) pos.x, y = (float) pos.y, z = (float) pos.z;
        put("cameraPosition", x, y, z);
        if (first) previousCamera.set(x, y, z);
        put("previousCameraPosition", previousCamera.x, previousCamera.y, previousCamera.z);
        previousCamera.set(x, y, z);
        put("eyeAltitude", y);
        float tick = client.getRenderTickCounter().getTickDelta(false);
        long time = client.world.getTimeOfDay();
        put("worldTime", Math.floorMod(time, 24000L)); put("worldDay", Math.floorDiv(time, 24000L));
        put("moonPhase", client.world.getMoonPhase());
        put("moonDiameter", WeatherState.moonDiameter);
        float angle = client.world.getSkyAngle(tick);
        double a = angle * Math.PI * 2, tilt = CameraFrame.skyTiltRadians(client.world);
        sunlight(angle, (float) -Math.sin(a), (float) (Math.cos(a) * Math.cos(tilt)), (float) (Math.cos(a) * Math.sin(tilt)));
        float rain = client.world.getRainGradient(tick);
        float[] lens = SpectralClient.tracing() ? SpectralClient.lastLens() : null;
        put("rainStrength", rain); put("wetness", lens != null && lens.length > 39 ? lens[39] : rain);
        put("thunderStrength", client.world.getThunderGradient(tick));
        var submersion = camera.getSubmersionType();
        put("isEyeInWater", submersion == net.minecraft.block.enums.CameraSubmersionType.LAVA ? 2
                : submersion == net.minecraft.block.enums.CameraSubmersionType.POWDER_SNOW ? 3 : 0);
        var eye = camera.getBlockPos();
        float block = client.world.getLightLevel(net.minecraft.world.LightType.BLOCK, eye);
        float sky = client.world.getLightLevel(net.minecraft.world.LightType.SKY, eye);
        float k = first ? 1 : 1 - (float) Math.exp(-dt * 2);
        eyeLight += (block - eyeLight) * k; eyeSky += (sky - eyeSky) * k;
        put("eyeBrightness", block * 16, sky * 16); put("eyeBrightnessSmooth", eyeLight * 16, eyeSky * 16);
        var player = client.player;
        put("nightVision", player != null && player.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.NIGHT_VISION) ? 1 : 0);
        put("blindness", player != null && player.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.BLINDNESS) ? 1 : 0);
        put("screenBrightness", client.options.getGamma().getValue().floatValue());
        var skyColor = client.world.getSkyColor(pos, tick);
        put("skyColor", (float) skyColor.x, (float) skyColor.y, (float) skyColor.z);
        float[] f = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
        fog(f[0], f[1], f[2], f.length > 3 ? f[3] : 1, com.mojang.blaze3d.systems.RenderSystem.getShaderFogStart(),
                com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd());
        put("hideGUI", client.options.hudHidden ? 1 : 0);
    }
}
