package dev.spectralgi;

import dev.spectralgi.api.Environment;

/**
 * Light look: a display post-process that suggests how strong and weak light feel (not a model of the eye).
 * Strong light blooms (the part of the image above display white spreads into a soft halo); in dark scenes (night,
 * caves) what is dim on screen loses its colour towards a cool grey, while torch-lit places keep theirs. Shared by the real-time
 * display (post.cu) and offline PNGs (NativeBridge.developImage). No game classes here: headless tools use it.
 */
final class Look {
    /** Default strengths: bloom (share of the excess light spread into the halo) and night look (max. desaturation). */
    static final float BLOOM = .35f, NIGHT = .7f;

    private Look() {}

    /** Display-relative linear image (1 = display white) with the light look at this exposure, or null if the native
     *  library is not available. */
    static float[] image(float[] rgb, int w, int h, float exposure, float[] camera, boolean look) {
        return image(rgb, w, h, exposure, camera, look, null);
    }

    static float[] image(float[] rgb, int w, int h, float exposure, float[] camera, boolean look, float[] water) {
        try {
            return develop(rgb, w, h, exposure, camera, look, water);
        } catch (RuntimeException | LinkageError e) {
            System.err.println("[SpectralGI] light look unavailable for the PNG: " + e);
            return null;
        }
    }

    /** Strict processing for tools that require the recorded transform. */
    static float[] develop(float[] rgb, int w, int h, float exposure, float[] camera, boolean look) {
        return develop(rgb, w, h, exposure, camera, look, null);
    }

    static float[] develop(float[] rgb, int w, int h, float exposure, float[] camera, boolean look, float[] water) {
        float[] out = new float[3 * w * h];
        if (!look && camera != null && camera.length >= Environment.FLOATS)
            camera = Environment.from(camera).highlights(0).snapshot();
        NativeBridge.developImageWater(rgb, w, h, exposure, look ? BLOOM : 0, look ? NIGHT : 0, out, camera, water);
        return out;
    }
}
