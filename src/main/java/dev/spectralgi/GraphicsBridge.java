package dev.spectralgi;

import dev.spectralgi.api.DiffusionProfile;
import dev.spectralgi.api.LeafOptics;
import dev.spectralgi.api.ModelSurface;
import dev.spectralgi.api.Pigment;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.MaterialGraph;
import dev.spectralgi.api.PackFile;
import dev.spectralgi.api.SpectralExtension;
import dev.spectralgi.api.SpectralIntegrator;
import dev.spectralgi.api.SpectralExtension.MaterialMode;
import java.nio.IntBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;

/** The only connection from the portable extension API to Fabric Loader and the local pack.
 * Callbacks see owned copies. An exception quarantines the provider, never a partial sprite or frame. */
final class GraphicsBridge {
    private GraphicsBridge() {}

    private static final class Provider {
        final String id;
        final SpectralExtension extension;
        boolean failed;

        Provider(String id, SpectralExtension extension) { this.id = id; this.extension = extension; }
        void fail(Throwable problem) {
            failed = true;
            SpectralClient.LOG.warn("Graphics extension {} disabled for this session", id, problem);
        }
    }
    private static final List<Provider> providers = providers();
    private static final Path path = Path.of(System.getProperty("spectralgi.graphics",
            Path.of("config", "spectralgi", "graphics.sgi").toString()));
    private static final PackFile local = new PackFile(path);
    private static CompletableFuture<Void> pending;
    private static long nextRefresh;

    private static List<Provider> providers() {
        List<Provider> result = new ArrayList<>();
        if (Settings.flag("extensions", true)) {
            var entries = FabricLoader.getInstance().getEntrypointContainers("spectralgi", SpectralExtension.class);
            for (var entry : entries) {
                String id = entry.getProvider().getMetadata().getId();
                try {
                    result.add(new Provider(id, entry.getEntrypoint()));
                    SpectralClient.LOG.info("Graphics extension {} loaded", id);
                } catch (RuntimeException | LinkageError problem) {
                    SpectralClient.LOG.warn("Graphics extension {} ignored", id, problem);
                }
            }
            result.sort(Comparator.comparing(p -> p.id));
        }
        return result;
    }

    private static boolean integratorsLoaded;

    /** Also reachable at the title screen before a world or a renderer exists. */
    static synchronized void loadIntegrators() {
        if (integratorsLoaded || !Settings.flag("extensions", true)) return;
        integratorsLoaded = true;
        var entries = FabricLoader.getInstance().getEntrypointContainers("spectralgi:integrator", SpectralIntegrator.class);
        for (var entry : entries) {
            String id = entry.getProvider().getMetadata().getId();
            try {
                var provider = entry.getEntrypoint();
                IntegratorProviders.register(id, provider);
                SpectralClient.LOG.info("Spectral integrator {} registered", provider.id());
            } catch (RuntimeException | LinkageError problem) {
                SpectralClient.LOG.warn("Spectral integrator from {} ignored", id, problem);
            }
        }
    }

    private static void refresh() {
        if (!local.reload()) return;
        if (local.error() == null) {
            var file = local.current();
            SpectralClient.LOG.info("Graphics pack {} stages {} words {} graphics_sha256={}",
                    path, file.stages(), file.wordCount(), file.isEmpty() ? "none" : file.fingerprint());
        } else SpectralClient.LOG.warn("Keeping previous graphics pack. {} {}", path, local.error());
    }
    private static GraphicsProgram localProgram() {
        long now = System.nanoTime();
        if (pending == null) {
            refresh(); // first frame and immediate photo captures must see the file
            pending = CompletableFuture.completedFuture(null);
            nextRefresh = now + 750_000_000L;
        } else if (now - nextRefresh >= 0 && pending.isDone()) {
            pending = CompletableFuture.runAsync(GraphicsBridge::refresh);
            nextRefresh = now + 750_000_000L;
        }
        return local.current();
    }
    static Path directory() { return path.toAbsolutePath().getParent(); }
    static String error() {
        String issue = local.error();
        return issue == null ? packs.error() : issue;
    }
    static int activeProviders() {
        int count = 0;
        for (var p : providers) if (!p.failed) ++count;
        return count;
    }
    static final LivePack packs = new LivePack();
    static GraphicsProgram program() { return packs.current(); }
    static boolean requiresSpectralWalk() { return program().requiresSpectralWalk(); }
    static int localStages() { return local.current().stages().size(); }
    static boolean hasProviders() { return !providers.isEmpty(); }

    static float[] apply(SpectralExtension.Frame frame, float[] camera, net.minecraft.client.world.ClientWorld world) {
        GraphicsProgram program = GraphicsProgram.EMPTY;
        for (var provider : providers) if (!provider.failed) {
            try {
                var environment = Environment.from(camera);
                try (var blocks = new LoadedBlocks(world, frame)) {
                    provider.extension.environment(frame, environment, blocks);
                }
                var next = Objects.requireNonNull(provider.extension.graphics(frame));
                program = program.overlay(next);
                camera = environment.snapshot();
            } catch (RuntimeException | LinkageError problem) { provider.fail(problem); }
        }
        String lastError = packs.error();
        program = packs.request(program, localProgram());
        if (packs.error() != null && !packs.error().equals(lastError))
            SpectralClient.LOG.warn("Skipping incompatible local graphics overlay. {}", packs.error());
        return program.isEmpty() ? camera : program.apply(camera);
    }

    static ModelSurface modelSurface(String block, ModelSurface.Part part, ModelSurface current) {
        for (var p : providers) if (!p.failed) {
            try { current = Objects.requireNonNull(p.extension.modelSurface(block, part, current)); }
            catch (RuntimeException | LinkageError problem) { p.fail(problem); }
        }
        return current;
    }

    static Pigment pigment(String id, Pigment current) {
        for (var p : providers) if (!p.failed) {
            try { current = Objects.requireNonNull(p.extension.pigment(id, current)); }
            catch (RuntimeException | LinkageError problem) { p.fail(problem); }
        }
        return current;
    }

    static LeafOptics leafOptics(String id, LeafOptics current) {
        for (var p : providers) if (!p.failed) {
            try { current = Objects.requireNonNull(p.extension.leafOptics(id, current)); }
            catch (RuntimeException | LinkageError problem) { p.fail(problem); }
        }
        return current;
    }

    static Optional<DiffusionProfile> diffusion(String id) {
        Optional<DiffusionProfile> current = Optional.empty();
        for (var p : providers) if (!p.failed) {
            try { current = Objects.requireNonNull(p.extension.diffusion(id, current)); }
            catch (RuntimeException | LinkageError problem) { p.fail(problem); }
        }
        return current;
    }

    record Edit(Provider provider, MaterialMode mode, MaterialGraph.Instance graph) {}
    static List<Edit> material(String id) {
        if (providers.isEmpty()) return List.of();
        List<Edit> edits = new ArrayList<>();
        for (var p : providers) if (!p.failed) {
            try {
                var mode = Objects.requireNonNull(p.extension.material(id));
                var graph = Objects.requireNonNull(p.extension.materialGraph(id)).orElse(null);
                if (mode != MaterialMode.SKIP || graph != null) edits.add(new Edit(p, mode, graph));
            } catch (RuntimeException | LinkageError problem) { p.fail(problem); }
        }
        return edits;
    }
    static boolean emitter(List<Edit> edits, boolean hasS) {
        for (var edit : edits) if (edit.mode == MaterialMode.EMITTER ||
            edit.graph != null && edit.graph.writes(MaterialGraph.Output.EMISSION, hasS)) return true;
        return false;
    }
    static boolean subsurface(List<Edit> edits, boolean hasS) {
        for (var edit : edits) if (edit.graph != null && edit.graph.writes(MaterialGraph.Output.SUBSURFACE, hasS))
            return true;
        return false;
    }
    /** Freeze the closed graphs on the render thread. A mixed callback
     * chain must retain its declaration order and thread affinity. */
    static List<MaterialGraph.Instance> pureGraphs(List<Edit> edits) {
        if (edits.isEmpty()) return List.of();
        var instances=new ArrayList<MaterialGraph.Instance>(edits.size());
        for (var edit : edits) if (!edit.provider.failed) {
            if (edit.mode!=MaterialMode.SKIP || edit.graph==null) return List.of();
            instances.add(edit.graph);
        }
        return List.copyOf(instances);
    }
    private static int[] copy(IntBuffer buffer, int offset, int stride, int w, int h) {
        int[] result = new int[Math.multiplyExact(w, h)];
        for (int y = 0; y < h; ++y) buffer.get(offset + stride*y, result, y*w, w);
        return result;
    }
    static void texture(List<Edit> edits, String id, int w, int h, int offset, int stride, boolean hasS, boolean hasN,
                        IntBuffer a, IntBuffer s, IntBuffer n) {
        for (var edit : edits) if (!edit.provider.failed) {
            // Only the closed renderer-owned graph can touch a strided atlas. Third-party
            // callbacks still get isolated copies and cannot retain a reference into the atlas.
            if (edit.graph != null) edit.graph.bake(w,h,offset,stride,hasS,hasN,a,s,n);
            if (edit.mode == MaterialMode.SKIP) continue;
            var t = new MaterialTexture(id, w, h, hasS, hasN,
                    copy(a, offset, stride, w, h), copy(s, offset, stride, w, h), copy(n, offset, stride, w, h));
            try {
                edit.provider.extension.texture(t);
                for (int y = 0; y < h; ++y) {
                    s.put(offset + stride*y, t.specular(), y*w, w);
                    n.put(offset + stride*y, t.normal(), y*w, w);
                }
            } catch (RuntimeException | LinkageError problem) { edit.provider.fail(problem); }
        }
    }
}
