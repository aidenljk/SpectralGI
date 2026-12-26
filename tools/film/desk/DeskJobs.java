package dev.spectralgi.desk;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;

/** Serialize the CPU look and native decoder. The UI may submit new
 * settings while one frame is developing. Skip superseded work and
 * suppress old results even when the older job has already finished. */
final class DeskJobs implements AutoCloseable {
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "SpectralGI film desk");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private final AtomicLong version = new AtomicLong();

    void invalidate() { version.incrementAndGet(); }

    <T> void submit(Callable<T> work, Consumer<T> success, Consumer<Throwable> error) {
        if (!SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("Use the UI thread");
        long id = version.incrementAndGet();
        worker.execute(() -> {
            if (version.get() != id) return;
            try {
                T result = work.call();
                SwingUtilities.invokeLater(() -> {
                    if (version.get() == id) success.accept(result);
                });
            } catch (Exception | LinkageError | OutOfMemoryError e) {
                SwingUtilities.invokeLater(() -> {
                    if (version.get() == id) error.accept(e);
                });
            }
        });
    }
    @Override public void close() {
        invalidate();
        worker.shutdown();
    }
}
