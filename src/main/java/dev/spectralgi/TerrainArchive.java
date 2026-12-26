package dev.spectralgi;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLongArray;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtInt;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtSizeTracker;
import net.minecraft.nbt.NbtString;
import net.minecraft.nbt.scanner.NbtScanQuery;
import net.minecraft.nbt.scanner.SelectiveNbtCollector;
import net.minecraft.world.storage.ChunkCompressionFormat;

/**
 * Optional single-player source. The worker owns no world, client or server.
 * Even a failed read must never issue a chunk ticket, open a region for
 * writing, touch an external chunk file or create an empty region.
 */
final class TerrainArchive implements AutoCloseable {
    private static final int GROUP = DistantMesh.GROUP;
    private static final NbtScanQuery[] FIELDS = {
        new NbtScanQuery(NbtString.TYPE, "Status"),
        new NbtScanQuery(NbtInt.TYPE, "xPos"), new NbtScanQuery(NbtInt.TYPE, "zPos"),
        new NbtScanQuery(NbtCompound.TYPE, "Heightmaps"), new NbtScanQuery(NbtList.TYPE, "sections")
    };
    private final ArrayBlockingQueue<StoredSurface[]> ready = new ArrayBlockingQueue<>(12);
    private final Path region;
    private final int bottom, height, limit;
    private final Thread reader;
    private record Center(int x, int z) {}
    private record Job(int x, int z, int distance) {}
    private volatile Center center, finished;
    private volatile boolean closed;
    private static final long EMPTY = Long.MIN_VALUE;
    private final AtomicLongArray visited = new AtomicLongArray(64 * 64);
    private final RegionChunkReader chunks = new RegionChunkReader();
    private volatile int errors;

    TerrainArchive(Path region, int bottom, int height, int limit) {
        this.region = region;
        this.bottom = bottom;
        this.height = height;
        this.limit = limit;
        for (int i = 0; i < visited.length(); ++i) visited.set(i,EMPTY);
        reader = Thread.ofPlatform().daemon().name("SpectralGI terrain reader").start(this::work);
    }

    synchronized void center(int x, int z) {
        if (center != null && Math.abs(center.x-x) < GROUP && Math.abs(center.z-z) < GROUP) return;
        center = new Center(x,z);
        notifyAll();
    }

    StoredSurface[] poll() { return ready.poll(); }
    boolean pending() { return reader.isAlive() && (finished != center || !ready.isEmpty()); }
    int errors() { return errors; }

    @Override public synchronized void close() {
        closed = true;
        reader.interrupt();
        ready.clear();
        notifyAll();
    }

    private void work() {
        try {
            while (!closed) {
                Center point;
                synchronized (this) {
                    while (!closed && center == finished) wait();
                    if (closed) return;
                    point = center;
                }
                scan(point);
                finished = point;
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void scan(Center point) throws InterruptedException {
        var jobs = new ArrayList<Job>();
        int reach = limit + GROUP;
        for (int z = (point.z-reach)&-GROUP; z <= point.z+reach; z += GROUP)
            for (int x = (point.x-reach)&-GROUP; x <= point.x+reach; x += GROUP) {
                if (visited.get(slot(x,z)) == key(x,z)) continue;
                int dx = x + GROUP/2 - point.x, dz = z + GROUP/2 - point.z;
                int d = dx*dx + dz*dz;
                if (d <= (reach+GROUP)*(reach+GROUP)) jobs.add(new Job(x,z,d));
            }
        jobs.sort(Comparator.comparingInt(Job::distance));
        for (Job job : jobs) {
            if (closed || center != point) break;
            // Claim before publication. A teleport can discard the batch
            // immediately after ready.put, even before readGroup returns.
            visited.set(slot(job.x,job.z),key(job.x,job.z));
            readGroup(job.x, job.z);
        }
    }

    private static int slot(int x, int z) { return (x >> 2 & 63) + 64 * (z >> 2 & 63); }
    private static long key(int x, int z) { return (long)x << 32 | (z & 0xffffffffL); }

    // The render thread retired or discarded this entire group. A
    // subsequent visit must load it again. Never retire a newer owner
    // of the same toroidal slot (including while a read is in flight).
    void discarded(int x, int z) {
        visited.compareAndSet(slot(x,z),key(x & -GROUP,z & -GROUP),EMPTY);
    }

    private void readGroup(int x, int z) throws InterruptedException {
        Path file = region.resolve("r." + (x >> 5) + "." + (z >> 5) + ".mca");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
        StoredSurface[] result = new StoredSurface[GROUP * GROUP];
        int size = 0;
        try (var input = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (!chunks.begin(input)) return;
            for (int j = 0; j < GROUP && !closed; ++j) for (int i = 0; i < GROUP && !closed; ++i) {
                try {
                    StoredSurface value = load(input,x+i,z+j);
                    if (value != null) result[size++] = value;
                } catch (RuntimeException | IOException invalidChunk) {
                    if (!closed) ++errors;
                }
            }
        } catch (IOException | SecurityException unavailable) {
            if (!closed) ++errors;
        }
        // Never hold a file open while waiting for the render thread.
        if (size != 0 && !closed) ready.put(size == result.length ? result : Arrays.copyOf(result,size));
    }

    private StoredSurface load(FileChannel input, int x, int z) throws IOException {
        ByteBuffer payload = chunks.chunk(input,x,z);
        if (payload == null) return null;
        var format = ChunkCompressionFormat.get(payload.get() & 255);
        if (format == null) return null;
        var collector = new SelectiveNbtCollector(FIELDS);
        try (var stream = new ByteArrayInputStream(payload.array(),payload.position(),payload.remaining());
             var data = new DataInputStream(new BufferedInputStream(format.wrap(stream)))) {
            net.minecraft.nbt.NbtIo.scan(data,collector,NbtSizeTracker.of(8L << 20));
        }
        return collector.getRoot() instanceof NbtCompound root
                ? StoredSurface.decode(root,x,z,bottom,height) : null;
    }
}
