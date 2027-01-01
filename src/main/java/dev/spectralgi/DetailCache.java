package dev.spectralgi;

import java.util.*;

/**
 * Render-thread ownership of high resolution slots. A referenced slot is
 * immutable. Wait until all users have been evicted or rebound to the base
 * texture before replacing a distant sprite with one closer to the camera.
 * A proxy stays valid until an upload succeeds and the section is rebuilt.
 */
final class DetailCache {
    final int[] ready;
    private final DetailLayout layout;
    private final int[] owner, refs;
    private final int[] fixed;
    private final int[] nearest=new int[3];
    private final Map<Long,BitSet> sections=new HashMap<>();
    private final LinkedHashSet<Integer> waiting=new LinkedHashSet<>();
    private final BitSet failed=new BitSet();
    private final Set<Long> retiring=new HashSet<>();
    private int unused;

    DetailCache(DetailLayout layout) {
        this.layout=layout;
        ready=layout.empty();
        refs=new int[ready.length];
        owner=new int[layout.slots];
        if(layout.side!=layout.unit && layout.slots>=layout.total) {
            // With room for everything, reserve all addresses by descending
            // size. Load order and teleports then cannot fragment the pool.
            var all=new BitSet();
            all.set(0,refs.length);
            fixed=layout.empty();
            layout.plan(all,new float[refs.length],layout.rows,fixed);
        } else fixed=null;
        unused=owner.length;
        Arrays.fill(owner,-1);
    }

    void reset() {
        sections.clear();
        Arrays.fill(refs,0);
        retiring.clear();
        waiting.clear();
        unused=owner.length;
    }

    void remove(long key) {
        retiring.remove(key);
        BitSet old=sections.remove(key);
        if (old==null) return;
        for(int id=old.nextSetBit(0);id>=0;id=old.nextSetBit(id+1)) {
            if(--refs[id]==0) {
                waiting.remove(id);
                if(ready[id]>=0) unused+=layout.span(id);
            }
        }
    }

    void track(long key,BitSet ids) {
        retiring.remove(key);
        if(ids.equals(sections.get(key))) return;
        remove(key);
        if(ids.isEmpty()) return;
        sections.put(key,ids);
        for(int id=ids.nextSetBit(0);id>=0;id=ids.nextSetBit(id+1)) {
            if(refs[id]++==0) {
                if(ready[id]>=0) unused-=layout.span(id);
                else if(!failed.get(id)) waiting.add(id);
            }
        }
    }

    int next() {
        if(unused==0 || busy()) return -1;
        int tried=0;
        for(int id:waiting) {
            int size=layout.span(id);
            if((tried & size)!=0) continue;
            if(slot(id)>=0) return id;
            tried|=size;
        }
        return -1;
    }
    boolean busy() { return !retiring.isEmpty(); }

    private void vacate(int id) {
        Arrays.fill(owner,ready[id],ready[id]+layout.span(id),-1);
        ready[id]=-1;
        if(refs[id]>0) {
            unused+=layout.span(id);
            waiting.add(id);
            for(var entry:sections.entrySet()) if(entry.getValue().get(id)) retiring.add(entry.getKey());
        }
    }

    /** Prefer close detail. Require a clear advantage (including a fixed
     * dead band near the eye) so normal camera bob cannot churn the cache. */
    int choose(float[] distances,Set<Long> pending) {
        if(waiting.isEmpty() || busy() || owner.length==0) return -1;
        // A large sprite may not fit while smaller ones still can.
        Arrays.fill(nearest,-1);
        for(int id:waiting) {
            int k=Integer.numberOfTrailingZeros(layout.span(id))/2;
            if(nearest[k]<0 || distances[id]<distances[nearest[k]]) nearest[k]=id;
        }
        for(;;) {
            int k=-1;
            for(int i=0;i<nearest.length;i++)
                if(nearest[i]>=0 && (k<0 || distances[nearest[i]]<distances[nearest[k]])) k=i;
            if(k<0) return -1;
            int id=nearest[k];
            if(slot(id)>=0) return id;
            int block=victim(layout.span(id),distances,distances[id]*1.8f+32.f);
            if(block>=0) {
                // All users of every overlapping sprite must acknowledge
                // the fallback before any part of this block can be reused.
                for(int i=block;i<block+layout.span(id);i++) if(owner[i]>=0) vacate(owner[i]);
                pending.addAll(retiring);
                return -1;
            }
            nearest[k]=-1;
        }
    }
    private int victim(int size,float[] distances,float threshold) {
        int best=-1;
        for(int i=0;i<owner.length;i+=size) {
            float near=Float.POSITIVE_INFINITY;
            for(int j=i;j<i+size;j++) {
                int old=owner[j];
                if(old>=0 && refs[old]>0) near=Math.min(near,distances[old]);
            }
            if(near>threshold) { threshold=near; best=i; }
        }
        return best;
    }
    int waiting() { return waiting.size(); }
    int active() {
        int n=0;
        for(int i=0;i<refs.length;i++) if(refs[i]>0 && ready[i]>=0) ++n;
        return n;
    }
    int slot(int id) {
        if(!waiting.contains(id) || busy() || unused<layout.span(id)) return -1;
        if(fixed!=null) return fixed[id];
        int size=layout.span(id);
        outer: for(int i=0;i<owner.length;i+=size) {
            for(int j=i;j<i+size;j++) if(owner[j]>=0 && refs[owner[j]]>0) continue outer;
            return i;
        }
        return -1;
    }

    void reject(int id) {
        failed.set(id);
        waiting.remove(id);
    }

    // The old owner may still be ready with no users. Forget it before
    // the very first byte changes, even if this upload is later cancelled.
    // Otherwise a returning section could bind two half-written textures.
    void begin(int id,int slot) {
        if(slot<0 || slot!=slot(id)) throw new IllegalStateException("Stale detail upload");
        int size=layout.span(id);
        for(int i=slot;i<slot+size;i++) if(owner[i]>=0) vacate(owner[i]);
    }

    void commit(int id,int slot,Set<Long> pending) {
        begin(id,slot);
        int size=layout.span(id);
        Arrays.fill(owner,slot,slot+size,id);
        ready[id]=slot;
        unused-=size;
        waiting.remove(id);
        for(var entry:sections.entrySet()) if(entry.getValue().get(id)) pending.add(entry.getKey());
    }
}
