package dev.spectralgi.desk;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.IIOImage;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** Save a derived copy, never an EXR, film, reference or previous proof.
 * The PNG carries a short recipe without local paths or user names. */
final class DeskExport {
    private DeskExport() {}

    static String recipe(FilmTake.Proof proof) {
        var s = proof.settings();
        var plane = proof.plane();
        return "SpectralGI Film Desk 1\n"
                + "layer=" + s.layer().name() + "\n"
                + "exposure=" + proof.exposure() + "\n"
                + "ev_twelfths=" + s.steps() + "\n"
                + "look=" + s.look() + "\n"
                + "display=" + (s.perceptual() ? "Oklab" : "legacy") + "\n"
                + "post=" + plane.take().postId(s) + "\n"
                + "reference_changed_pixels=" + (proof.match() == null ? "unknown" : proof.match().changed()) + "\n";
    }

    static Path save(Path file, FilmTake.Proof proof) throws IOException {
        Path target = file.toAbsolutePath().normalize();
        if (target.getFileName() == null || !target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png"))
            throw new IOException("Choose a new PNG file");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        Path tmp = Files.createTempFile(target.getParent(), ".sgi-proof-", ".part");
        try {
            write(tmp, proof.display(), recipe(proof));
            return Files.move(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void write(Path tmp, BufferedImage image, String note) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("png").next();
        try (var stream = Files.newOutputStream(tmp);
             var out = new MemoryCacheImageOutputStream(stream)) {
            writer.setOutput(out);
            var param = writer.getDefaultWriteParam();
            var meta = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(image), param);
            var root = new IIOMetadataNode("javax_imageio_png_1.0");
            var section = new IIOMetadataNode("tEXt");
            var entry = new IIOMetadataNode("tEXtEntry");
            entry.setAttribute("keyword", "SpectralGI");
            entry.setAttribute("value", note);
            section.appendChild(entry);
            root.appendChild(section);
            meta.mergeTree(root.getNodeName(), root);
            writer.write(null, new IIOImage(image, null, meta), param);
        } finally {
            writer.dispose();
        }
    }
}
