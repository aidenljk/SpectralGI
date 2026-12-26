package dev.spectralgi;

import dev.spectralgi.RenderQueue.Job;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.EOFException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/** A photo film, the stopping budget and two independent sampling sequences. The per-pixel counts
 * already include both devices. A partial CPU pass uses a seed but cannot count as a full pass. */
final class RenderCheckpoint {
    private static final int MAGIC = 0x53474350, VERSION = 4;
    // Change the estimator revision when old samples no longer estimate the same image.
    static final String ESTIMATOR = "spectral-20261220-34";
    private static final Set<String> DISPLAY_ONLY = Set.of("samples", "timeLimit", "noiseThreshold", "stopMetric",
            "denoiser", "png", "exr", "fps", "shutterAngle", "timeSamples", "interpolate", "devices", "eye", "look", "shaderPack");

    record Request(Path from, boolean keep) {}

    final String signature;
    boolean keep;
    int pass, iteration, cpuPasses, cpuSeed, gpuPasses;
    double seconds;
    ByteBuffer sum, sq, alb, nor, motion;

    private RenderCheckpoint(String signature) { this.signature = signature; }
    static Path file(Job job) { return job.output().resolve("checkpoint.bin"); }

    /** Keep the previous recovery point until render.txt and all requested layers are published. */
    void published(Job job) {
        if (keep) return;
        try { Files.deleteIfExists(file(job)); }
        catch (IOException e) {
            System.out.println("[SpectralGI] render " + job.id + ": could not remove completed checkpoint: " + e);
        }
    }

    static RenderCheckpoint start(OfflineSettings s, int w, int h, String scene) {
        TreeMap<Object, Object> options = new TreeMap<>(s.save());
        DISPLAY_ONLY.forEach(options::remove);
        String patch = System.getenv("SPECTRALGI_SKY_PATCH");
        if (patch != null && patch.startsWith("0")) options.put("skyPatch", "off");
        if (s.external()) options.put("revision", IntegratorProviders.require(s.provider).revision());
        return new RenderCheckpoint(options + "@" + w + "x" + h + "/" + ESTIMATOR + "/" + scene);
    }

    void restore(Job job, int w, int h) {
        Path path = file(job);
        if (!Files.isRegularFile(path)) return;
        try { read(path, w, h); }
        catch (IOException | RuntimeException e) {
            System.out.println("[SpectralGI] render " + job.id + ": checkpoint ignored: " + e);
        }
    }

    /** A requested continuation must succeed or fail explicitly. Never substitute a fresh render. */
    void read(Path path, int w, int h) throws IOException {
        try (var file = Files.newInputStream(path);
             var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(file, RenderIO.CHUNK)))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION || !in.readUTF().equals(signature))
                throw new IOException("Checkpoint version, scene, camera, graphics pack, estimator or settings differ");
            int budget = in.readInt(), index = in.readInt();
            double elapsed = in.readDouble();
            int completed = in.readInt(), next = in.readInt(), gpu = in.readInt();
            if (budget < 0 || index < 0 || completed < 0 || next < completed || gpu < 0 || gpu > budget
                    || budget > (long) gpu + completed || !Double.isFinite(elapsed) || elapsed < 0)
                throw new IOException("Invalid checkpoint counters");
            RenderIO io = new RenderIO();
            int bytes = RenderIO.bytes(w, h, 16);
            ByteBuffer a = io.read(in, bytes), b = io.read(in, bytes), c = io.read(in, bytes), d = io.read(in, bytes);
            ByteBuffer first = io.read(in, bytes);
            if (in.read() != -1) throw new IOException("Unexpected data after film");
            // Publish only after verifying the complete gzip record, including its checksum.
            pass = budget; iteration = index; seconds = elapsed;
            cpuPasses = completed; cpuSeed = next; gpuPasses = gpu;
            sum = a; sq = b; alb = c; nor = d;
            if (budget > 0 || index > 0 || next > 0) motion = first;
        } catch (EOFException truncated) {
            throw new IOException("Incomplete film checkpoint " + path, truncated);
        }
    }

    /** The depth and motion plane is written by pass zero alone. On a resumed
     * photo the newly allocated device plane is empty, so retain the first one.
     * The other four buffers on the device include the restored accumulation. */
    void snapshot(int w, int h, boolean cpu, boolean finish) {
        if (alb == null) { alb = RenderQueue.direct(w, h); nor = RenderQueue.direct(w, h); }
        ByteBuffer first = motion == null ? RenderQueue.direct(w, h) : null;
        NativeBridge.offlineRead(sum, sq, alb, nor, first);
        if (first != null) motion = first;
        if (cpu) {
            if (finish) NativeBridge.offlineCpuStop();
            NativeBridge.offlineCpuRead(sum, sq, alb, nor);
        }
    }

    /** Called immediately after offlineRead and (if active) offlineCpuRead. Never use a live CPU
     * counter to label the film: another scanline could already have been published. */
    void save(Job job, int w, int h, boolean gpu, boolean cpu, double elapsed) throws IOException {
        int gpuNow = gpu ? NativeBridge.offlinePasses() : gpuPasses;
        int cpuNow = cpu ? NativeBridge.offlineCpuSnapshotPasses() : 0;
        int next = cpu ? NativeBridge.offlineCpuNextSeed() : cpuSeed;
        int budget = pass + (gpu ? gpuNow - gpuPasses : cpuNow);
        int index = gpu ? NativeBridge.offlineIteration() : iteration;
        write(job, w, h, budget, index, gpuNow, cpuNow, next, elapsed);
    }

    // The extension film already lives in these host buffers. All complete
    // passes count once, including passes restored from an earlier run.
    void saveExtension(Job job, int w, int h, int samples, double elapsed) throws IOException {
        write(job, w, h, samples, samples, samples, 0, 0, elapsed);
    }

    private void write(Job job, int w, int h, int budget, int index, int gpuNow, int cpuNow,
                       int next, double elapsed) throws IOException {
        try {
            RenderIO io = new RenderIO();
            int size = RenderIO.bytes(w, h, 16);
            RenderIO.checkpoint(file(job), 5L * size, out -> {
                out.writeInt(MAGIC); out.writeInt(VERSION); out.writeUTF(signature);
                out.writeInt(budget); out.writeInt(index); out.writeDouble(elapsed);
                out.writeInt(cpuPasses + cpuNow); out.writeInt(next); out.writeInt(gpuNow);
                for (ByteBuffer channel : new ByteBuffer[]{sum, sq, alb, nor, motion}) io.write(out, channel, size);
            });
            if (job.headless)
                System.out.printf(java.util.Locale.ROOT, "[SpectralGI] render %s: %d samples, %.1f s, checkpoint saved%n",
                        job.id, budget, elapsed);
        } catch (IOException e) {
            if (keep) throw e;
            System.out.println("[SpectralGI] render " + job.id + ": checkpoint not written: " + e);
        }
    }
}
