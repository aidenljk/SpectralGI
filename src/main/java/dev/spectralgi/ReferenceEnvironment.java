package dev.spectralgi;

import dev.spectralgi.api.Environment;
import java.lang.ref.WeakReference;
import java.util.Arrays;

/** One reference exposure owns both the sky clock and the extended
 * environment, including local events and the graphics program. */
final class ReferenceEnvironment<W> {
    record Controls(int revision, boolean hideFlash, float sunTilt, boolean lightLook) {}

    private WeakReference<W> owner = new WeakReference<>(null);
    private long previousTick;
    private float[] input, frozen;
    private double originX, originZ;
    private Controls controls;

    boolean belongsTo(W world) { return owner.get() == world; }

    /** A new dimension or a clock rewind also resets the weather simulation. */
    boolean enter(W world, long tick) {
        boolean changed = !belongsTo(world) || tick < previousTick;
        previousTick = tick;
        if (changed) {
            owner = new WeakReference<>(world);
            release();
        }
        return changed;
    }

    private void release() {
        input = frozen = null;
        controls = null;
    }

    /** Null controls release the reference. On a miss the caller evaluates
     * providers with the new world state, then freezes their complete result. */
    float[] replay(float[] camera, Controls requested, double x, double z) {
        if (requested == null || !requested.equals(controls) || frozen == null
                || !Arrays.equals(input, 28, 32, camera, 28, 32)) {
            release();
            return null;
        }
        // A pack can supply its own meter or gain. If a user edit could
        // affect that override, let the provider evaluate it again.
        boolean external = frozen[26] != input[26] || frozen[27] != input[27];
        if (external && (input[26] != camera[26] || input[27] != camera[27])) {
            release();
            return null;
        }
        float[] result = frozen.clone();
        System.arraycopy(camera, 0, result, 0, 14);
        result[19] = camera[19];
        result[23] = camera[23];
        if (!external) {
            result[26] = camera[26];
            result[27] = camera[27];
        }
        if (originX != x || originZ != z)
            return Environment.from(result).translateEvents((float)(originX-x), (float)(originZ-z)).snapshot();
        return result;
    }

    void freeze(float[] camera, float[] environment, Controls requested, double x, double z) {
        input = camera.clone();
        frozen = environment.clone();
        controls = requested;
        originX = x;
        originZ = z;
    }
}
