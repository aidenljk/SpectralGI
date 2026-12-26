import java.awt.image.Raster;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import javax.imageio.ImageIO;

/** Bake terrain visibility and reflectance along the eight-phase orbit.
 * Run from the repository root. The input grids are from NASA SVS, CGI Moon Kit.
 * There are no downloads during builds. See tools/spectrum/README.md. */
public final class LunarData {
    private static final Path OUTPUT = Path.of("src/main/resources/assets/spectralgi/lunar.bin");
    private static final int SIDE = 512;
    private static final double RADIUS_KM = 1737.4;

    private record Grid(Raster raster, double unit) {
        static Grid read(Path path, String hash, int width, int channels) throws Exception {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var stream = Files.newInputStream(path)) {
                byte[] bytes = new byte[65536];
                for (int n; (n = stream.read(bytes)) >= 0;) digest.update(bytes, 0, n);
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(hash))
                throw new IOException("Unexpected data revision in " + path);
            var r = ImageIO.read(path.toFile()).getRaster();
            if (r.getWidth() != width || r.getHeight() != width/2 || r.getNumBands() != channels)
                throw new IOException("Unexpected dimensions in " + path);
            return new Grid(r, width / (2 * Math.PI));
        }

        double sample(double lon, double lat, int band) {
            double x = (lon + Math.PI) * unit - .5;
            double y = Math.clamp((Math.PI/2 - lat) * unit - .5, 0., raster.getHeight()-1.);
            int i = (int)Math.floor(x), j = Math.min((int)y, raster.getHeight()-2);
            double u = x-i, v = y-j;
            i = Math.floorMod(i,raster.getWidth());
            int k = (i+1)%raster.getWidth();
            return (1-v)*((1-u)*raster.getSampleDouble(i,j,band) + u*raster.getSampleDouble(k,j,band))
                    + v*((1-u)*raster.getSampleDouble(i,j+1,band) + u*raster.getSampleDouble(k,j+1,band));
        }

        private double channel(double lon, double lat, int band) {
            double x = sample(lon,lat,band)/65535.;
            return x <= .04045 ? x/12.92 : StrictMath.pow((x+.055)/1.055, 2.4);
        }
        double albedo(double lon, double lat) {
            return .2126*channel(lon,lat,0) + .7152*channel(lon,lat,1) + .0722*channel(lon,lat,2);
        }
    }

    private static byte unorm(double x) {
        return (byte)Math.round(255 * Math.clamp(x, 0., 1.));
    }

    // All eight incident directions and the eye lie in the same plane.
    // Slice the terrain perpendicular to north and trace each contour from
    // the subsolar point in both directions. From the Sun only the part
    // of an edge extending beyond every earlier edge is visible. This also
    // clips the visible fraction of an edge that emerges from a shadow.
    private record Projection(double[] lo, double[] hi, double[] slope) {
        Projection(int n) {
            this(new double[n],new double[n],new double[n]);
        }

        void sweep(double[] radius, double[] sin, int phase) {
            int n = radius.length;
            for (int sign = -1; sign <= 1; sign += 2) {
                double u = 0, horizon = 0;
                int i = (n - phase * n/8) % n;
                for (int j = 1; j <= n/2; j++) {
                    int next = (i+sign+n) % n;
                    double v = radius[next] * sin[j];
                    int k = sign > 0 ? i : next;
                    slope[k] = v-u;
                    double a = v > horizon ? (horizon-u)/(v-u) : 1;
                    lo[k] = sign > 0 ? a : 0;
                    hi[k] = sign > 0 ? 1 : 1-a;
                    horizon = Math.max(horizon,v);
                    u = v;
                    i = next;
                }
            }
        }
    }

    private static final int[] PHASES = {0,1,2,3,5,6,7};
    private static final int SLICES = 4;

    private static byte[] project(Grid colour, Grid dem) {
        int n = dem.raster.getWidth(), count = PHASES.length;
        var out = ByteBuffer.allocate(16 + count*SIDE*SIDE).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(0x554c4753).putInt(2).putInt(SIDE).putInt(count);
        double[] sin = new double[n], radius = new double[n], lat = new double[n];
        for (int i = 0; i < n; i++) sin[i] = StrictMath.sin(i/dem.unit);
        sin[n/2] = 0;
        Projection[] views = new Projection[count];
        Arrays.setAll(views,k -> new Projection(n));
        Projection eye = views[0];
        double[] samples = new double[SIDE*count];
        for (int row = 0; row < SIDE; row++) {
            Arrays.fill(samples,0.);
            for (int sub = 0; sub < SLICES; sub++) {
                double y = 2*(row + (sub+.5)/SLICES)/SIDE - 1;
                double base = StrictMath.asin(y);
                for (int i = 0; i < n; i++) {
                    double lon = i/dem.unit;
                    double r = 1 + dem.sample(lon,base,0)/RADIUS_KM;
                    // One correction for the displacement of the geographic
                    // latitude on a slice of fixed projected height.
                    lat[i] = StrictMath.asin(Math.clamp(y/r,-1.,1.));
                    r = 1 + dem.sample(lon,lat[i],0)/RADIUS_KM;
                    radius[i] = StrictMath.sqrt(Math.max(0,r*r-y*y));
                }
                for (int k = 0; k < count; k++) views[k].sweep(radius,sin,PHASES[k]);
                for (int i = 0; i < n; i++) {
                    if (eye.lo[i] >= eye.hi[i]) continue;
                    double x = .5*SIDE*(1 + radius[i]*sin[i]), dx = .5*SIDE*eye.slope[i];
                    double albedo = colour.albedo((i+.5)/dem.unit, .5*(lat[i]+lat[(i+1)%n]));
                    for (int k = 0; k < count; k++) {
                        Projection light = views[k];
                        double a = Math.max(eye.lo[i],light.lo[i]), b = Math.min(eye.hi[i],light.hi[i]);
                        if (a >= b) continue;
                        // The dot products with light and eye have the same
                        // normalization. The two projected edge lengths give
                        // the Lommel-Seeliger ratio cos(i)/(cos(i)+cos(e)).
                        double f = albedo*light.slope[i]/(light.slope[i]+eye.slope[i]);
                        double left = Math.max(0,x+dx*a), right = Math.min(SIDE,x+dx*b);
                        for (int col = (int)left; col < right; col++) {
                            double overlap = Math.min(right,col+1)-Math.max(left,col);
                            samples[col*count+k] += f*overlap;
                        }
                    }
                }
            }
            for (double x : samples) out.put(unorm(StrictMath.sqrt(x/SLICES)));
        }
        return out.array();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !(args[1].equals("--check") || args[1].equals("--write")))
            throw new IllegalArgumentException("java tools/spectrum/LunarData.java <directory> --check|--write");
        ImageIO.setUseCache(false);
        var folder = Path.of(args[0]);
        var colour = Grid.read(folder.resolve("lroc_color_16bit_srgb_4k.tif"),
                "9731fa8af425b6c2f88f277ecca82bf8c603f3743894f64ed7b25c5bfefa22ff", 4096, 3);
        var dem = Grid.read(folder.resolve("ldem_16.tif"),
                "1ea42bf44f7e9d694f79c3afa7145f97fbf06cc67372067d9fe73dce43bad796", 5760, 1);
        byte[] result = project(colour,dem);
        if (args[1].equals("--write")) Files.write(OUTPUT, result);
        else if (!Arrays.equals(Files.readAllBytes(OUTPUT),result))
            throw new IOException("Generated lunar surface differs from " + OUTPUT);
        var sha = MessageDigest.getInstance("SHA-256");
        System.out.printf(Locale.ROOT, "%d samples, SHA-256 %s%n", SIDE*SIDE,
                HexFormat.of().formatHex(sha.digest(result)));
    }
}
