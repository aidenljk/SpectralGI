package dev.spectralgi;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

public final class LinearRgbTest {
    static void check(boolean good) { if (!good) throw new AssertionError("Linear RGB conversion"); }
    static double y(float[] p, int i) { return .2126*p[i] + .7152*p[i+1] + .0722*p[i+2]; }

    public static void main(String[] args) throws Exception {
        int w = 257, h = 47;
        float[] p = new float[3*w*h];
        float[] edge = {-.25f,.9f,14, 12,-1,4, 4,9,-2, 1,0,200, -4,0,-1,
                        -Float.MAX_VALUE,Float.MAX_VALUE,1f, -4,1,1, 0,0,0};
        System.arraycopy(edge,0,p,0,edge.length);
        Random rng = new Random(48795);
        for (int i = edge.length; i < p.length; i++) p[i] = Math.scalb(rng.nextFloat()*3-1, rng.nextInt(-80,80));
        FilmImage film = new FilmImage(w,h,3,p.clone());
        float[] q = film.nonnegativeRgb().pixels();
        check(Arrays.equals(film.pixels(), p));
        check(q[0] == 0 && q[2] > 1 && q[4] == 0 && q[8] == 0 && q[11] == 200);
        for (int i = 0; i < p.length; i += 3) {
            boolean valid = p[i] >= 0 && p[i+1] >= 0 && p[i+2] >= 0;
            for (int j = i; j < i+3; j++) check(Float.isFinite(q[j]) && q[j] >= 0 && (!valid || p[j] == q[j]));
            double y = Math.max(0, y(p,i));
            check(Math.abs(y(q,i)-y) <= y*1.e-7);
        }
        Path dir = Files.createTempDirectory("linear-rgb");
        Path raw = dir.resolve("film.exr"), exr = dir.resolve("color.exr"), pfm = dir.resolve("color.pfm");
        Path npy = dir.resolve("pixels.npy");
        try {
            ExrWriter.write(raw,w,h,p);
            Headless.main(new String[]{"rgb",raw.toString(),exr.toString()});
            film.saveRgb(pfm);
            check(Arrays.equals(FilmImage.rgb(raw).pixels(),p));
            check(Arrays.equals(FilmImage.rgb(exr).pixels(),q));
            byte[] body = Files.readAllBytes(pfm);
            String header = "PF\n"+w+" "+h+"\n-1.0\n";
            check(new String(body,0,header.length(),StandardCharsets.US_ASCII).equals(header));
            float[] rgb = new float[q.length];
            ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).position(header.length()).asFloatBuffer().get(rgb);
            check(Arrays.equals(rgb,q));
            Headless.main(new String[]{"rgb",raw.toString(),npy.toString()});
            byte[] file = Files.readAllBytes(npy);
            ByteBuffer block = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
            check((block.get() & 255) == 0x93 && new String(file,1,5,StandardCharsets.US_ASCII).equals("NUMPY"));
            check(block.getShort(6) == 1);
            int start = 10 + Short.toUnsignedInt(block.getShort(8));
            check(start % 64 == 0 && file[start-1] == '\n' && file.length == start + q.length*4);
            String spec = new String(file,10,start-10,StandardCharsets.US_ASCII);
            check(spec.contains("'<f4'") && spec.contains("False") && spec.contains("(47, 257, 3)"));
            block.position(start).asFloatBuffer().get(rgb);
            for (int row=0;row<h;row++) check(Arrays.equals(rgb,row*w*3,(row+1)*w*3,q,(h-row-1)*w*3,(h-row)*w*3));
            try { film.saveRgb(raw); throw new AssertionError("Overwrote source"); }
            catch (IOException expected) {}
            check(Arrays.equals(FilmImage.rgb(raw).pixels(),p));
            for (Path f : new Path[]{exr,pfm,npy}) {
                Path other=dir.resolve("other-"+f.getFileName());
                try {
                    if(f.equals(pfm)) FilmImage.convertRgb(raw,other);
                    else film.saveRgb(other);
                    check(Files.mismatch(f,other)==-1);
                } finally { Files.deleteIfExists(other); }
            }
            Files.delete(pfm);
            film.pixels()[p.length-1] = Float.NaN;
            try { film.saveRgb(pfm); throw new AssertionError("Accepted nonfinite RGB"); }
            catch (IllegalArgumentException expected) {}
            check(!Files.exists(pfm));
            // Reverse-order export fails on its final row. No partial PFM.
            ExrWriter.write(raw,w,h,film.pixels());
            try { FilmImage.convertRgb(raw,pfm); throw new AssertionError("Nonfinite EXR"); }
            catch (IOException expected) { check(expected.getMessage().contains("Nonfinite")); }
            check(!Files.exists(pfm));

            // The validation VM has a 16 MiB heap. The source has
            // more than 18 MiB of samples, even without its headers.
            int wide=2049, high=768;
            ExrWriter.writeColor(raw,wide,high,(row,out) -> {
                for(int i=0;i<out.length;i+=3) {
                    out[i]=-.1f;
                    out[i+1]=row+1;
                    out[i+2]=.5f;
                }
            },false);
            FilmImage.convertRgb(raw,pfm);
            check(Files.size(pfm)==12L*wide*high+("PF\n"+wide+" "+high+"\n-1.0\n").length());
            try(var in=Files.newInputStream(pfm)) {
                in.skipNBytes(Files.size(pfm)-12L*wide*high);
                ByteBuffer pixel=ByteBuffer.wrap(in.readNBytes(12)).order(ByteOrder.LITTLE_ENDIAN);
                check(pixel.getFloat()==0 && pixel.getFloat()>high-1 && pixel.getFloat()>.5f);
            }
        } finally {
            for (Path path : new Path[]{raw,exr,pfm,npy,dir}) Files.deleteIfExists(path);
        }
        System.out.println("PASS nonnegative scene-linear RGB");
    }
}
