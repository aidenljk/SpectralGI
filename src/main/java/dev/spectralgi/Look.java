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
        return image(rgb, w, h, exposure, camera, look, water, null);
    }

    static float[] image(float[] rgb, int w, int h, float exposure, float[] camera, boolean look, float[] water,
                         byte[] surfaces) {
        return image(rgb,w,h,exposure,camera,look,water,surfaces,0);
    }

    static float[] image(float[] rgb, int w, int h, float exposure, float[] camera, boolean look, float[] water,
                         byte[] surfaces,float spread) {
        try {
            return develop(rgb, w, h, exposure, camera, look, water, surfaces,spread);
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
        return develop(rgb, w, h, exposure, camera, look, water, null);
    }

    static float[] develop(float[] rgb, int w, int h, float exposure, float[] camera, boolean look, float[] water,
                           byte[] surfaces) {
        return develop(rgb,w,h,exposure,camera,look,water,surfaces,0);
    }

    static float[] develop(float[] rgb, int w, int h, float exposure, float[] camera, boolean look, float[] water,
                           byte[] surfaces, float spread) {
        float[] out = new float[3 * w * h];
        if (!look && camera != null && camera.length >= Environment.FLOATS)
            camera = Environment.from(camera).highlights(0).snapshot();
        NativeBridge.developLensImage(rgb, w, h, exposure, look ? BLOOM : 0, look ? NIGHT : 0, out, camera, water, surfaces,spread);
        return out;
    }

    static float spread(OfflineSettings s,float[] camera,int w,int h) {
        if (!s.look || !s.lens.enabled() || Environment.moonPhase(camera)<0 || camera[15]>=0
                || !(camera[12]>0 && camera[13]>0)) return 0;
        // The reconstruction filter and denoiser can carry the beam slightly
        // beyond the geometric circle of confusion. Include this support too.
        double pixel=2*camera[12]*Math.max(camera[13]/w,1./h);
        return (float)(s.lens.infinityRadius(camera[12],camera[13]) +
                pixel*(Math.max(0,s.filterRadius-.5)+(s.denoiser==OfflineSettings.Denoiser.NONE?0:1)));
    }

    /** Protect fully covered pixels, including black emitters. The guide normal
     *  is accumulated with zero for a sky miss. A partial silhouette can still
     *  carry the direct beam. One bit per pixel only for a visible lit phase. */
    static byte[] surfaces(int w, int h, boolean look, float[] camera, float[] albedo, float[] normal, int gw, int gh) {
        int phase = Environment.moonPhase(camera);
        if (!look || phase < 0 || phase == 4 || camera[15] >= 0 || camera[24] <= 0
                || camera[3]*camera[14] + camera[4]*camera[15] + camera[5]*camera[16] >= 0
                || albedo == null || normal == null || gw <= 0 || gh <= 0
                || albedo.length != 3L*gw*gh || normal.length != albedo.length) return null;
        byte[] bits = new byte[(Math.multiplyExact(w, h) + 7) >>> 3];
        for (int y = 0; y < h; y++) {
            int row = (int)((y + .5)*gh/h)*gw;
            for (int x = 0; x < w; x++) {
                int k = 3*(row + (int)((x + .5)*gw/w));
                float n2 = normal[k]*normal[k] + normal[k+1]*normal[k+1] + normal[k+2]*normal[k+2];
                if (n2 < .99999f && (n2 > 0 || (albedo[k] == 0 && albedo[k+1] == 0 && albedo[k+2] == 0))) continue;
                int i = y*w+x;
                bits[i >>> 3] |= (byte)(1 << (i & 7));
            }
        }
        return bits;
    }
}
