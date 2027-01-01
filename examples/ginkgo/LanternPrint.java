import dev.spectralgi.FilmImage;
import dev.spectralgi.SceneSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;

/** Develop a lantern-lit still from a SpectralGI photo with a depth pass.
 * Preserve the camera's exposure on sky rays. On foreground surfaces use
 * a logarithmic response above a chosen luminance, before lens bloom.
 * Input EXRs, camera settings and emitted radiance stay unchanged.
 */
public final class LanternPrint {
    static void compress(float[] image, float[] depth, float gain, double knee, double latitude) {
        if (image.length!=depth.length || image.length%3!=0 || !Float.isFinite(gain) || gain<0
                || !(knee>0 && latitude>0 && Double.isFinite(knee) && Double.isFinite(latitude)))
            throw new IllegalArgumentException("Invalid film or curve");
        for (int p=0;p<image.length;p+=3) {
            if (!(depth[p]>0)) continue;
            double y=gain*(.2126*image[p]+.7152*image[p+1]+.0722*image[p+2]);
            if (!(y>knee) || !Double.isFinite(y)) continue;
            double mapped=knee+latitude*Math.log1p((y-knee)/latitude);
            float scale=(float)(mapped/y);
            for (int c=0;c<3;c++) image[p+c]*=scale;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=3 && args.length!=5)
            throw new IllegalArgumentException("capture.sgscene photoFolder new.png [knee latitude]");
        var view=SceneSnapshot.readView(Path.of(args[0]));
        Path dir=Path.of(args[1]), file=dir.resolve("denoised.exr");
        var image=FilmImage.rgb(Files.isRegularFile(file)?file:dir.resolve("beauty.exr"));
        var depth=FilmImage.rgb(dir.resolve("depth.exr"));
        if (image.width()!=depth.width() || image.height()!=depth.height())
            throw new IllegalArgumentException("Depth must match the camera film");
        double knee=args.length==5?Float.parseFloat(args[3]):.8;
        double latitude=args.length==5?Float.parseFloat(args[4]):.65;
        compress(image.pixels(),depth.pixels(),view.exposure(),knee,latitude);
        Path weather=dir.resolve("weather.exr");
        if (Files.isRegularFile(weather)) image=image.withWeather(FilmImage.weather(weather));
        image.savePng(Path.of(args[2]),view.exposure(),view.camera(),true);
    }
}