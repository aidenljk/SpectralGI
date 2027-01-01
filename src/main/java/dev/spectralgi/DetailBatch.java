package dev.spectralgi;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** A small ordered ring for the atlas stitch. A worker owns its buffers
 * through decode. The render thread then owns them until the next take.
 * No worker touches texture pages, game code for a provider, or GL. */
final class DetailBatch<K,V> implements AutoCloseable {
    // Native decoders also need workspace outside the Java heap. A small
    // heap is a useful hint on memory-constrained instances. Settings can
    // override this conservative default independently of the detail pool.
    static int workers(long heapBytes,int processors) {
        int limit=Math.clamp(heapBytes>>30,1,4);
        return Math.clamp(processors/3,1,limit);
    }

    private final ExecutorService pool;
    private final Iterator<K> input;
    private final BiConsumer<K,V> decode;
    private final ArrayDeque<Future<V>> pending=new ArrayDeque<>();
    private V previous;

    DetailBatch(List<K> work,int workers,Supplier<V> storage,BiConsumer<K,V> read) {
        if(workers<1 || workers>8) throw new IllegalArgumentException("Invalid decoder count");
        input=work.iterator();
        decode=read;
        pool=workers==1 || work.size()<2?null:Executors.newFixedThreadPool(Math.min(workers,work.size()),
                Thread.ofPlatform().daemon().name("SpectralGI PBR ",0).factory());
        try {
            int slots=Math.min(work.size(),pool==null?1:workers+1);
            for(int i=0;i<slots;i++) schedule(storage.get());
        } catch(RuntimeException|Error problem) {
            close();
            throw problem;
        }
    }
    private void schedule(V slot) {
        var item=input.next();
        if(pool==null) {
            decode.accept(item,slot);
            pending.add(CompletableFuture.completedFuture(slot));
        } else pending.add(pool.submit(()->{ decode.accept(item,slot); return slot; }));
    }
    V take() {
        if(previous!=null && input.hasNext()) schedule(previous);
        try {
            return previous=pending.remove().get();
        } catch(ExecutionException failed) {
            if(failed.getCause() instanceof Error error) throw error;
            if(failed.getCause() instanceof RuntimeException problem) throw problem;
            throw new IllegalStateException("Block texture decoding failed",failed.getCause());
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Block texture decoding interrupted",interrupted);
        }
    }
    @Override public void close() {
        if(pool!=null) pool.close();
        previous=null;
        pending.clear();
    }
}
