package dev.spectralgi;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Set;

import static dev.spectralgi.DistantMesh.GROUP;

/** Bounded toroidal storage. Owners are validated before every lookup so a
 * teleport or a negative coordinate cannot alias an earlier landscape. */
final class DistantGrid {
    interface Near extends DistantMesh.Boundary {
        boolean covered(int x, int z);
        // A stationary camera can still change the boundary between
        // detailed terrain and reduced columns. Local edits invalidate
        // individual tiles separately.
        default long coverageKey() { return 0; }
    }

    /** The receiver must consume the buffer immediately. Zero means evict. */
    interface Upload { void put(int x, int z, ByteBuffer data, int count); }

    private static final int SIDE = 256 / GROUP;
    private static final int COVERED = -2;
    private static final class Patch {
        final int x, z;
        final DistantTile[] tiles = new DistantTile[GROUP * GROUP];
        long plan, installed;  // a nibble for each chunk, zero when absent
        int quads, priority;
        long covered, rim;
        boolean revealed, repair, selected;

        Patch(int x, int z) { this.x = x & -GROUP; this.z = z & -GROUP; }
        boolean owns(int x, int z) { return this.x == (x & -GROUP) && this.z == (z & -GROUP); }
    }

    private final Patch[] slots = new Patch[SIDE * SIDE];
    private final Set<Patch> changed = new LinkedHashSet<>(), retired = new LinkedHashSet<>();
    private final LinkedHashSet<Patch> pending = new LinkedHashSet<>();
    private final Patch[] batch = new Patch[8];
    private final View live;
    private final Upload upload;
    private final boolean packed;
    private ByteBuffer staging;
    private ByteBuffer captureStaging;
    private int cx, cz, limit = -1, groups, quads, tiles;
    private long coverage;

    DistantGrid(Near near, Upload upload) {
        this(near,upload,false);
    }
    DistantGrid(Near near, Upload upload, boolean packed) {
        this.live = new View(near);
        this.upload = upload;
        this.packed = packed;
    }

    private static int index(int x, int z) { return (x >> 2 & (SIDE-1)) + (z >> 2 & (SIDE-1)) * SIDE; }
    private static int cell(int x, int z) { return (x & 3) + (z & 3) * GROUP; }
    private Patch patch(int x, int z) {
        Patch p = slots[index(x,z)];
        return p != null && p.owns(x,z) ? p : null;
    }
    DistantTile tile(int x, int z) {
        Patch p = patch(x,z);
        return p == null ? null : p.tiles[cell(x,z)];
    }
    boolean resident(int x, int z) {
        Patch p = patch(x,z);
        return p != null && (p.installed >>> (4*cell(x,z)) & 15) != 0;
    }

    private final class View implements DistantMesh.Grid {
        private final Near near;
        View(Near near) { this.near = near; }
        @Override public DistantTile tile(int x, int z) { return DistantGrid.this.tile(x,z); }
        @Override public HorizonTile fine(int x, int z) { return near.fine(x,z); }
        @Override public HorizonTile clippedBy(int x, int z, int nx, int nz) {
            return near.clippedBy(x,z,nx,nz);
        }
        private int desired(DistantTile t, int layer) {
            if (t == null || t.empty()) return -1;
            // Live terrain keeps complete outer patches. Captures and
            // small radii clip each individual chunk to the disk.
            if (this != live || limit < 18) {
                int dx = t.x-cx, dz = t.z-cz;
                if (dx*dx+dz*dz > limit*limit) return -1;
            }
            return near.covered(t.x,t.z) ? COVERED : layer;
        }
        @Override public int level(int x, int z) {
            if (this == live) {
                Patch p = patch(x,z);
                return p == null ? -1 : levelAt(profile(p),cell(x,z));
            }
            int d = nearest(x,z);
            return d > limit*limit ? -1 : desired(tile(x,z),detail(d));
        }
    }

    // Choose one level at the nearest chunk in a group. Bound both
    // offsets before squaring, including after a long-distance teleport.
    private int nearest(int x, int z) {
        int a = (x & -GROUP) - cx, b = (z & -GROUP) - cz;
        if (Math.abs(a) > limit+2*GROUP || Math.abs(b) > limit+2*GROUP) return Integer.MAX_VALUE;
        a = Math.max(0,Math.max(a,1-GROUP-a));
        b = Math.max(0,Math.max(b,1-GROUP-b));
        return a*a + b*b;
    }

    void put(DistantTile t) { put(t,null); }

    interface Retire { void discarded(int x, int z); }

    void put(DistantTile t, Retire retire) {
        int slot = index(t.x,t.z), i = cell(t.x,t.z);
        Patch p = slots[slot];
        if (p == null || !p.owns(t.x,t.z)) {
            if (p != null) {
                if (retire != null) retire.discarded(p.x,p.z);
                pending.remove(p);
                changed.remove(p);
                if (p.installed != 0) retired.add(p);
            }
            slots[slot] = p = new Patch(t.x,t.z);
        }
        DistantTile old = p.tiles[i];
        if ((old != null && t.archived && !old.archived) || t.same(old)) return;
        p.tiles[i] = t;
        invalidate(t.x,t.z);
    }

    /** Fine meshes also call this on removal or replacement, even if the
     * reduced heights have not changed. The seam still has to move. */
    void invalidate(int x, int z) {
        mark(patch(x,z));
        mark(patch(x-1,z)); mark(patch(x+1,z));
        mark(patch(x,z-1)); mark(patch(x,z+1));
    }
    private void mark(Patch p) { if (p != null) changed.add(p); }
    private void queue(Patch owner, Patch p, int side, long before, long handoff) {
        if (p == null) return;
        long after = profile(owner);
        if (p.installed != 0 && present(before) == present(after)
                && !affected(owner,p,side,before,after)) return;
        pending.add(p);
        if ((present(p.installed) & handoff) != 0) p.repair = true;
    }

    void discardArchive() {
        for (Patch p : slots) if (p != null) {
            for (int i = 0; i < p.tiles.length; ++i) {
                DistantTile t = p.tiles[i];
                if (t != null && t.archived) {
                    p.tiles[i] = null;
                    invalidate(t.x,t.z);
                }
            }
        }
    }

    private static int detail(int distance) {
        return distance <= 18*18 ? 0 : distance <= 32*32 ? 1 : distance <= 56*56 ? 2 : 3;
    }

    private long plan(Patch p, View view) {
        long mask = 0, covered = 0, rim = 0;
        int d = nearest(p.x,p.z);
        if (d <= limit*limit) {
            int layer = detail(d);
            for (int i=0; i<p.tiles.length; ++i) {
                int level = view.desired(p.tiles[i],layer);
                if (level == COVERED) covered |= 1L << (i*4);
                if (level >= 0) mask |= (long)(level+1) << (i*4);
            }
        } else if (view == live && limit >= 18 && d <= (limit+GROUP)*(limit+GROUP)) {
            // Known chunks one group beyond the radius can enter next
            // frame. Clip live walls without installing those neighbours.
            long layer = detail(limit*limit)+1L;
            for (int i=0; i<p.tiles.length; ++i) {
                DistantTile t = p.tiles[i];
                if (t != null && !t.empty() && !view.near.covered(t.x,t.z)) rim |= layer << (i*4);
            }
        }
        if (view == live) {
            p.revealed = ((p.revealed ? ~0L : p.covered) & present(mask) & ~present(p.installed)) != 0;
            p.covered = covered;
            p.plan = mask;
            p.rim = rim;
        }
        return mask;
    }

    private static long present(long levels) {
        return (levels | levels >>> 1 | levels >>> 2) & 0x1111111111111111L;
    }
    private static int count(long levels) { return Long.bitCount(present(levels)); }

    private void remove(Patch p) {
        p.repair = false;
        if (p.installed == 0) return;
        upload.put(p.x,p.z,null,0);
        --groups;
        quads -= p.quads;
        tiles -= count(p.installed);
        p.installed = p.quads = 0;
    }

    // A teleport can move by millions of blocks. Only active tiles have a
    // small squared distance and only those enter the upload queue.
    private int distance(Patch p) {
        int x = p.x+GROUP/2-cx, z = p.z+GROUP/2-cz;
        return x*x + z*z;
    }

    private int priority(Patch p) {
        // Keep the handoff and interior additions ahead of repairs.
        // Refresh a released edge before extending the outer fringe.
        int d = distance(p);
        if (p.revealed) return d;
        boolean grows = (present(p.plan) & ~present(p.installed)) != 0;
        int order = grows ? (d < limit*limit ? 1 : 3) : (p.repair ? 2 : 4);
        return d + order*65536;
    }

    private boolean overlaps(Patch p) {
        long bits = present(p.installed) & ~present(p.plan);
        for (; bits != 0; bits &= bits-1) {
            int i = Long.numberOfTrailingZeros(bits) >> 2;
            DistantTile t = p.tiles[i];
            if (t == null || t.empty() || live.near.covered(t.x,t.z)) return true;
        }
        return false;
    }

    private static int levelAt(long mask, int cell) {
        return (int)(mask >>> (4*cell) & 15)-1;
    }

    // A far LOD switch keeps the same footprint. The first reduced
    // level borders detailed terrain and retains the near handoff order.
    private static boolean switching(Patch p) {
        if (p.plan == p.installed) return false;
        long cells = present(p.plan);
        // All occupied nibbles share a level. Level zero encodes as 1.
        return cells == present(p.installed) && cells != p.plan && cells != p.installed;
    }

    private static long drawMask(Patch p) {
        return !p.selected && switching(p) ? p.installed : p.plan;
    }

    // Only selected switches may clip another patch to their target
    // heights. A sample in the rim never contributes a horizontal face.
    private static long profile(Patch p) {
        return p.rim | drawMask(p);
    }

    // Only the higher side owns a soil wall. If a neighbour never
    // exposes a changed strip, it need not be rebuilt for that switch.
    // A roof or a missing sample conservatively requires both owners.
    private static boolean affected(Patch p, Patch q, int dir, long prev, long target) {
        boolean eastWest = dir < 2;
        int end = (dir & 1)*(GROUP-1), border = (dir & 1)*15;
        for (int a=0; a<GROUP; ++a) {
            int i = eastWest ? end + a*GROUP : a + end*GROUP;
            int j = i ^ (eastWest ? 3 : 12);
            int from = levelAt(prev,i), to = levelAt(target,i);
            int level = levelAt(q.installed,j);
            if (from == to || level < 0) continue;
            if (from < 0 || to < 0) return true;
            DistantTile t = p.tiles[i], other = q.tiles[j];
            if (t == null || other == null) return true;
            int step = 2 << Math.min(level,Math.min(from,to));
            for (int b=0; b<16; b+=step) {
                int u = eastWest ? border : b, v = eastWest ? b : border;
                int prevCell = DistantTile.index(from,u,v), nextCell = DistantTile.index(to,u,v);
                int facing = DistantTile.index(level,eastWest ? 15-u : u,eastWest ? v : 15-v);
                if (t.span(prevCell,0) != 0 || t.span(nextCell,0) != 0
                        || other.span(facing,0) != 0) return true;
                float old = t.height(prevCell), next = t.height(nextCell);
                if (old != next && other.height(facing) > Math.min(old,next)) return true;
            }
        }
        return false;
    }

    private Patch neighbour(Patch p, int side) {
        int step = (side & 1) == 0 ? -GROUP : GROUP;
        return side < 2 ? patch(p.x+step,p.z) : patch(p.x,p.z+step);
    }

    private int neighbours(Patch p, int n) {
        for (int side=0; side<4; ++side) {
            Patch q = neighbour(p,side);
            if (q == null || q.installed == 0 || present(q.plan) != present(q.installed)) continue;
            int i = 0;
            while (i < n && batch[i] != q) ++i;
            if (i < n || !affected(p,q,side,p.installed,p.plan)) continue;
            if (n == batch.length) return n+1;
            batch[n++] = q;
        }
        return n;
    }

    // Project exactly the switches that fit in this frame. A supporting
    // patch can redraw its old level now and switch in a later batch.
    private int switchBatch(Patch p, int budget, int reserve) {
        batch[0] = p;
        int n = neighbours(p,1);
        if (n > budget && reserve >= 5) {
            // A switch plus its boundary can always lead the next frame.
            // Try smaller jobs nearby without moving it behind the queue.
            int attempts = 8;
            for (Patch q : pending) {
                if (q == p) continue;
                batch[0] = q;
                n = switching(q) ? neighbours(q,1) : 1;
                if (n <= budget) { p = q; break; }
                if (--attempts == 0) break;
            }
            if (n > budget) {
                Arrays.fill(batch,null);
                return 0;
            }
        }
        if (n > budget) {
            // Even a caller with a one-patch budget must make progress.
            for (int i=1; i<n; ++i) pending.addFirst(batch[i]);
            n = 1;
        }
        p.selected = true;
        // Adjacent switches can share a support. Look from every
        // member of the batch so diagonal steps also fit together.
        int limit = Math.min(budget,batch.length);
        for (int i=0; i<n; ++i) {
            for (int side=0; side<4; ++side) {
                Patch q = neighbour(batch[i],side);
                if (q == null || q.selected || !switching(q)) continue;
                int k = 0;
                while (k<n && batch[k]!=q) ++k;
                if (k==n) {
                    if (n==limit) continue;
                    batch[n] = q;
                }
                int count = neighbours(q,k==n ? n+1 : n);
                if (count > limit) continue;
                q.selected = true;
                n = count;
            }
        }
        try {
            for (int i=0; i<n; ++i) {
                Patch q = batch[i];
                if (q.selected || !switching(q)) pending.remove(q);
                replace(q);
            }
        } finally {
            for (int i=0; i<n; ++i) batch[i].selected = false;
            Arrays.fill(batch,null);
        }
        return n;
    }

    private void replace(Patch p) {
        if (staging == null) staging = DistantMesh.staging(packed);
        int n = DistantMesh.write(staging,live,p.x,p.z,packed);
        if (n == 0) { remove(p); return; }
        upload.put(p.x,p.z,staging,n);
        quads += n-p.quads;
        if (p.installed == 0) ++groups;
        long mask = drawMask(p);
        tiles += count(mask) - count(p.installed);
        p.installed = mask;
        p.revealed = p.repair = false;
        p.quads = n;
    }

    boolean sync(int x, int z, int radius, int budget) {
        long key = live.near.coverageKey();
        boolean moved = x != cx || z != cz || radius != limit || key != coverage;
        if (!moved && changed.isEmpty() && pending.isEmpty() && retired.isEmpty()) return false;
        coverage = key;
        for (Patch p : retired) remove(p);
        retired.clear();
        cx = x; cz = z; limit = radius;
        if (moved) {
            for (Patch p : slots) if (p != null) {
                long old = p.plan, before = profile(p), covered = p.covered;
                plan(p,live);
                if (old != p.plan) changed.add(p);
                long delta = before ^ profile(p);
                if (delta == 0) continue;
                long near = covered ^ p.covered;
                // Shift the covered nibbles to the opposite patch edge.
                if ((delta & 0x000f000f000f000fL) != 0)
                    queue(p,patch(p.x-GROUP,p.z),0,before,(near & 0x000f000f000f000fL)<<12);
                if ((delta & 0xf000f000f000f000L) != 0)
                    queue(p,patch(p.x+GROUP,p.z),1,before,(near & 0xf000f000f000f000L)>>>12);
                if ((delta & 0xffffL) != 0) queue(p,patch(p.x,p.z-GROUP),2,before,near<<48);
                if ((delta >>> 48) != 0) queue(p,patch(p.x,p.z+GROUP),3,before,near>>>48);
            }
        }
        // Reserve at most one extra batch for near handoffs. A teleport,
        // draw-distance change or disabling archive data can expose many
        // patches at once. Never let that trigger an unbounded upload.
        int reserve = budget;
        boolean handoff = false;
        // Plan every changed neighbour before an immediate replacement
        // reads its profile, including edits made without camera motion.
        if (!moved) for (Patch p : changed) plan(p,live);
        for (Patch p : changed) {
            if (p.plan == 0) {
                pending.remove(p);
                remove(p);
            } else if (overlaps(p)) {
                // A newly detailed cell must disappear immediately. Preserve
                // all other columns in its group with a single replacement.
                pending.remove(p);
                if (budget > -reserve) {
                    replace(p);
                    --budget;
                } else {
                    remove(p);
                    pending.add(p);
                }
            } else {
                handoff |= p.revealed;
                pending.add(p);
            }
        }
        changed.clear();
        if (moved || handoff) {
            pending.removeIf(p -> p.plan == 0);
            var work = pending.toArray(Patch[]::new);
            for (Patch p : work) p.priority = priority(p);
            Arrays.sort(work,Comparator.comparingInt(p -> p.priority));
            pending.clear();
            pending.addAll(Arrays.asList(work));
        }
        while (!pending.isEmpty() && budget > -reserve) {
            Patch p = pending.getFirst();
            if (budget <= 0 && !p.revealed) break;
            if (switching(p)) {
                int n = switchBatch(p,budget,reserve);
                if (n == 0) break;
                budget -= n;
            } else {
                pending.removeFirst();
                replace(p);
                --budget;
            }
        }
        return true;
    }

    /** Captures use independent near coverage but the same bounded data. */
    void capture(Near near, Upload output) {
        View view = new View(near);
        for (Patch p : slots) if (p != null && plan(p,view) != 0) {
            if (captureStaging == null) captureStaging = DistantMesh.staging();
            int n = DistantMesh.write(captureStaging,view,p.x,p.z);
            if (n > 0) output.put(p.x,p.z,captureStaging,n);
        }
    }

    void clear(boolean evict) {
        if (evict) {
            for (Patch p : retired) remove(p);
            for (Patch p : slots) if (p != null) remove(p);
        }
        changed.clear(); pending.clear(); retired.clear();
        Arrays.fill(batch,null);
        Arrays.fill(slots,null);
        groups = quads = tiles = 0;
        limit = -1;
    }

    int count() { return groups; }
    int faces() { return quads; }
    int tiles() { return tiles; }
    int pending() { return pending.size(); }
}
