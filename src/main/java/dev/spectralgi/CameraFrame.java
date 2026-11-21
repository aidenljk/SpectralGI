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
    private final float[] result = new float[24];
    private int calls;
    private static final float qaTime = Boolean.getBoolean("spectralgi.qa")
            ? Settings.number("qaTime", -1, -1, 86400) : -1;
    private Vec3d sky = new Vec3d(.4, .6, .95);

    float[] read(Camera cam, ClientWorld world, Matrix4f view, Matrix4f projection, float tick) {
        inverse.set(projection).mul(view).invert();
        eye.set(0, 0, 1, 0).mul(inverse);
        eye.div(eye.w);
        inverse.transformProject(center.set(0, 0, -1));
        inverse.transformProject(right.set(1, 0, -1)).sub(center);
        inverse.transformProject(up.set(0, 1, -1)).sub(center);
        center.sub(eye.x, eye.y, eye.z);
        float vlen = up.length(), flen = center.length();
        Vec3d pos = cam.getPos();
        result[0] = (float)(pos.x + eye.x); result[1] = (float)(pos.y + eye.y); result[2] = (float)(pos.z + eye.z);
        result[12] = vlen / flen; result[13] = right.length() / vlen;
        vector(3, center.normalize()); vector(6, right.normalize()); vector(9, up.normalize());
        float angle = world.getSkyAngleRadians(tick);
        result[14] = -(float)Math.sin(angle); result[15] = (float)Math.cos(angle); result[16] = 0;
        result[17] = world.getDimension().hasSkyLight()
                ? Math.clamp(result[15] * 5, 0, 1) * (1 - .86f * world.getRainGradient(tick)) : 0;
        result[18] = (world.getTime() % 1_728_000L + tick) * .05f;
        if (qaTime >= 0) result[18] = qaTime;
        result[19] = cam.getSubmersionType() == CameraSubmersionType.WATER ? 1 : 0;
        if ((calls++ & 7) == 0) sky = world.getSkyColor(pos, tick);
        result[20] = linear(sky.x); result[21] = linear(sky.y); result[22] = linear(sky.z);
        result[23] = Scene.coverageRadius();
        return result;
    }

    private static float linear(double x) { return (float)(x <= .04045 ? x / 12.92 : Math.pow((x + .055)/1.055, 2.4)); }
    private void vector(int i, Vector3f v) { result[i] = v.x; result[i + 1] = v.y; result[i + 2] = v.z; }
}
