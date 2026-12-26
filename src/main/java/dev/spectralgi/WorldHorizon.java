package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.chunk.WorldChunk;

/**
 * One-block detail for columns actually sent by the server. DistantTerrain
 * owns coarser levels and the optional single-player archive. The exact
 * mesh owns the near box. No layer requests a chunk.
 * Distant tiles are ordinary triangle instances, visible in reflections and shadows.
 */
final class WorldHorizon implements HorizonTile.Neighbours, DistantGrid.Near {
    private static final int SIDE = 64, COUNT = SIDE * SIDE, SECTORS = LandscapeExtent.SECTORS;
    private static final int LIMIT = Settings.integer("horizonChunks", 24, 0, 30);
    private static final int MAX_QUADS = Settings.integer("horizonQuads", 550000, 5000, 1500000);
    static boolean export = Settings.flag("captureHorizon", false);
    private static final boolean LOG = Boolean.getBoolean("spectralgi.horizonLog");
    private static final boolean TERRAIN_EDGE = Settings.flag("terrainEdge", true);
    private static final boolean FILL_RING = Settings.flag("horizonRing", true);
    private static final int KEY = SceneSnapshot.HORIZON_KEY_Y;
    private final HorizonTile[] tiles = new HorizonTile[COUNT];
    private final int[] quads = new int[COUNT], floor = new int[COUNT], ceiling = new int[COUNT];
    private final BitSet edited = new BitSet(COUNT);
    private final LongLinkedOpenHashSet updates = new LongLinkedOpenHashSet();
    private final DistantTerrain distant = new DistantTerrain(this);
    private final TerrainEdge edge = new TerrainEdge();
    private final HorizonPalette palette = new HorizonPalette();
    private final int[] refreshed = new int[COUNT];
    private final LinkedHashSet<Integer> pending = new LinkedHashSet<>();
    private final BlockPos.Mutable cursor = new BlockPos.Mutable();
    private final float[] ranges = new float[SECTORS], reflectance = new float[3];
    private ByteBuffer staging;
    private int cx, cy, cz, rd, exact, vertical, scan, frame, resident, total;
    private boolean enabled, changed;
    private int viewX, viewZ;

    private static int index(int x, int z) { return (x & (SIDE - 1)) + (z & (SIDE - 1)) * SIDE; }
    @Override public HorizonTile get(int x, int z) {
        HorizonTile t = tiles[index(x, z)];
        return t != null && t.x == x && t.z == z ? t : null;
    }

    @Override public long coverageKey() {
        // Both radii determine ownership. Slab and mesh changes invalidate locally.
        return (long)rd << 32 | (exact & 0xffffffffL);
    }

    // A queued or budget-limited tile outside this square has no fine
    // geometry yet. Allow its reduced mesh until the upload succeeds.
    private int protectedRadius() { return FILL_RING ? exact : Math.max(rd,exact); }

    // Keep this decision independent of client and graphics state.
    static final class Corner {
        static boolean contains(int dx, int dz, int rd, int exact) {
            return Math.max(Math.abs(dx),Math.abs(dz)) <= exact && dx*dx + dz*dz > rd*rd;
        }

        static boolean owned(int quads, int floor, int ceiling) {
            return quads != 0 || floor <= ceiling;
        }
    }

    // The corners of the exact square lie outside the guaranteed game
    // disk. A single empty column here shadows a whole wedge of the
    // terrain edge field. Keep its reduced mesh until a slab or fine
    // mesh takes over. Bound both offsets before squaring.
    private boolean traceCorner(int dx, int dz) {
        return FILL_RING && Corner.contains(dx,dz,rd,exact);
    }

    @Override public boolean covered(int x, int z) {
        // Vanilla sends a rounded neighbourhood. Reserving the four missing
        // corners of a square cut four notches in the visible landscape.
        int dx = x-cx, dz = z-cz;
        if (get(x,z) != null) {
            int i = index(x,z);
            if (traceCorner(dx,dz)) return Corner.owned(quads[i],floor[i],ceiling[i]);
            return quads[i] != 0 || Math.max(Math.abs(dx),Math.abs(dz)) <= protectedRadius();
        }
        return dx*dx + dz*dz <= rd*rd || earlyDetail(x,z);
    }

    // Section uploads can precede the first heightmap sample. In these
    // corners an older archive mesh must also yield to actual detail.
    private boolean earlyDetail(int x, int z) {
        if (traceCorner(x-cx,z-cz))
            for (int y = cy-vertical; y <= cy+vertical; ++y)
                if (Scene.resident(x,y,z)) return true;
        return false;
    }

    @Override public HorizonTile fine(int x, int z) { return covered(x,z) ? get(x,z) : null; }
    @Override public HorizonTile clippedBy(int x, int z, int nx, int nz) {
        int i = index(x,z);
        // A detailed vertical slab already owns its own walls. Only a
        // complete one-block mesh delegates its clipped roof to the seam.
        return quads[i] != 0 && floor[i] > ceiling[i] ? get(nx,nz) : null;
    }

    /** After NativeBridge.reset(). The old world and its geometry must never leak across joins. */
    void clear() {
        distant.clear(false);
        edge.reset();
        palette.clear();
        Arrays.fill(tiles, null);
        Arrays.fill(quads, 0);
        Arrays.fill(refreshed, 0);
        Arrays.fill(ranges, 0);
        pending.clear();
        updates.clear();
        edited.clear();
        resident = total = frame = scan = 0;
        enabled = false;
        changed = true;
    }

    void sync(ClientWorld world, BlockPos pos, int distance, int radius, int yRange) {
        boolean on = LIMIT > 0 && world != null && world.getDimension().hasSkyLight() && WeatherState.sky;
        if (!on) {
            if (enabled) {
                for (int i = 0; i < COUNT; ++i) remove(i);
                distant.clear(true);
                if (edge.side() != 0) NativeBridge.terrainEdge(0,0,0,null);
                clear();
            }
            return;
        }
        ++frame;
        int x = pos.getX() >> 4, y = pos.getY() >> 4, z = pos.getZ() >> 4;
        if (!enabled || x != cx || y != cy || z != cz || rd != distance || exact != radius || vertical != yRange) {
            enabled = changed = true;
            cx = x; cy = y; cz = z;
            rd = distance; exact = radius; vertical = yRange;
            var rebuild = new java.util.ArrayList<Integer>();
            for (int i = 0; i < COUNT; ++i) {
                if (tiles[i] == null) continue;
                if (syncDetail(i) || edited.get(i)) remove(i);
                if (wants(tiles[i])) {
                    // A queued tile can already have an older mesh. Keep
                    // edits and neighbour repairs across a camera move.
                    if (quads[i] == 0 || pending.contains(i)) rebuild.add(i);
                } else remove(i);
            }
            edited.clear();
            rebuild.sort(java.util.Comparator.<Integer,Boolean>comparing(i -> !partialCorner(i))
                    .thenComparingInt(i -> distance(tiles[i])));
            pending.clear();
            pending.addAll(rebuild);
        }
        for (int i = edited.nextSetBit(0); i >= 0; i = edited.nextSetBit(i+1)) {
            if (syncDetail(i)) {
                // A proxy never remains over a newly resident detailed section.
                remove(i);
                if (wants(tiles[i])) enqueue(i);
                else pending.remove(i);
            }
        }
        edited.clear();
        // No block lookup during a stationary reference accumulation.
        if (!SpectralClient.reference) observe(world);
        if (!pending.isEmpty()) {
            if (staging == null) staging = HorizonTile.staging();
            int budget = 6;
            for (var it = pending.iterator(); it.hasNext() && budget > 0;) {
                int i = it.next(); it.remove();
                HorizonTile t = tiles[i];
                if (!wants(t)) { remove(i); continue; }
                --budget;
                int count = t.write(staging, this, floor[i], ceiling[i]);
                if (count == 0 || !reserve(i, count)) { remove(i); continue; }
                NativeBridge.section(t.x, KEY, t.z, staging, count);
                if (quads[i] == 0) resident++;
                total += count - quads[i];
                quads[i] = count;
                distant.invalidate(t.x,t.z);
                changed = true;
            }
        }
        changed |= distant.sync(world,palette,cx,cz);
        if (changed && TERRAIN_EDGE) {
            int outer = distant.count() == 0 ? 0 : DistantTerrain.radius + 4;
            int span = Math.min(100, Math.max(Math.max(rd,LIMIT),outer));
            if (edge.update(cx,cz,span,this::installed))
                NativeBridge.terrainEdge(edge.x(),edge.z(),edge.side(),edge.values());
        }
        if (changed || Math.abs(viewX - pos.getX()) >= 4 || Math.abs(viewZ - pos.getZ()) >= 4) {
            viewX = pos.getX(); viewZ = pos.getZ();
            measure();
            changed = false;
        }
        if (LOG && frame % 120 == 0) {
            distant.log();
            SpectralClient.LOG.info("Horizon: {} tiles, {} quads, {} pending, forward ranges {}", resident, total, pending.size(), ranges);
        }
    }

    // A partial slab excludes the reduced mesh but leaves the rest of the
    // column to the fine mesh. Finish these handoffs within the same budget.
    private boolean partialCorner(int i) {
        HorizonTile t = tiles[i];
        return quads[i] == 0 && floor[i] <= ceiling[i] && traceCorner(t.x-cx,t.z-cz);
    }

    private void enqueue(int i) {
        if (partialCorner(i)) pending.addFirst(i);
        else pending.add(i);
    }

    /** Keep the detailed slab free of overlapping proxy faces. */
    private boolean wants(HorizonTile t) {
        if (!inCache(t)) return false;
        int i = index(t.x,t.z);
        return t.outside(floor[i],ceiling[i]);
    }

    private boolean inCache(HorizonTile t) {
        if (t == null || t.empty()) return false;
        // Bound both offsets before squaring. A teleport can cross millions of blocks.
        return Math.abs(t.x - cx) <= LIMIT && Math.abs(t.z - cz) <= LIMIT && distance(t) <= LIMIT * LIMIT;
    }

    private int distance(HorizonTile t) {
        int x = t.x - cx, z = t.z - cz;
        return x*x + z*z;
    }

    void detailChanged(int x, int z) {
        if (!enabled) return;
        if (get(x,z) != null) edited.set(index(x,z));
        else if (traceCorner(x-cx,z-cz)) distant.invalidate(x,z);
    }

    void terrainChanged(int x, int z, boolean packet) {
        // Fresh chunks have their own scan. A fill can deliver tens of
        // thousands of notifications for just a few columns. Retain full
        // coordinates across teleports and bound a paused reference view.
        if (!enabled || (packet && get(x,z) == null)) return;
        if (updates.add(ChunkPos.toLong(x,z)) && updates.size() > COUNT) updates.removeFirstLong();
    }

    /** The square trace limit is not a guarantee of actual residency.
     * MC can withhold entire columns at its circular culling boundary. Keep
     * the central region for the game during streaming and never use an
     * opaque surface proxy to fill a cave between two detailed sections. */
    private boolean syncDetail(int i) {
        HorizonTile t = tiles[i];
        int dx = t.x-cx, dz = t.z-cz, d = Math.max(Math.abs(dx),Math.abs(dz));
        int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
        // Raster terrain between the trace cap and the render distance
        // casts no shadows and cannot appear in reflections. Continue the
        // one-block surface through it while the mesh budget permits.
        // Closer vanilla geometry still wins the per-pixel depth test.
        if (d <= protectedRadius()) {
            if (d > exact || d < Math.min(4,exact)) {
                lo = (cy-vertical)*16;
                hi = (cy+vertical+1)*16-1;
            } else {
                for (int y = cy-vertical; y <= cy+vertical; ++y) if (Scene.resident(t.x,y,t.z)) {
                    lo = Math.min(lo,y*16);
                    hi = y*16+15;
                }
            }
        }
        boolean changed = lo != floor[i] || hi != ceiling[i];
        // A first or last detailed section can change ownership without
        // ever removing a fine mesh, including at a stationary camera.
        if (Corner.owned(quads[i],lo,hi) != Corner.owned(quads[i],floor[i],ceiling[i]) && traceCorner(dx,dz))
            distant.invalidate(t.x,t.z);
        floor[i] = lo;
        ceiling[i] = hi;
        return changed;
    }

    /** When the budget is tight, an observed tile below the camera takes
     * precedence over one at the edge of the world. Never evict an exact mesh. */
    private boolean reserve(int i, int count) {
        while (total + count - quads[i] > MAX_QUADS) {
            int far = distance(tiles[i]), candidate = -1;
            for (int k = 0; k < COUNT; ++k) if (quads[k] != 0) {
                int d = distance(tiles[k]);
                if (d > far) { candidate = k; far = d; }
            }
            if (candidate == -1) return false;
            remove(candidate);
        }
        return true;
    }

    private void remove(int i) {
        if (quads[i] == 0) return;
        HorizonTile t = tiles[i];
        NativeBridge.remove(t.x, KEY, t.z);
        distant.invalidate(t.x,t.z);
        total -= quads[i];
        quads[i] = 0;
        resident--;
        changed = true;
    }

    private void observe(ClientWorld world) {
        int d = Math.min(rd + 2, LIMIT), size = d * 2 + 1;
        int fresh = 6, old = 1;
        var manager = world.getChunkManager();
        for (int probe = 0; probe < 32 && !updates.isEmpty() && fresh > 0; probe++) {
            long key = updates.removeFirstLong();
            int x = ChunkPos.getPackedX(key), z = ChunkPos.getPackedZ(key);
            if (Math.abs(x-cx) > LIMIT || Math.abs(z-cz) > LIMIT) continue;
            WorldChunk chunk = manager.getWorldChunk(x,z,false);
            if (chunk == null || !chunk.hasHeightmap(Heightmap.Type.MOTION_BLOCKING)) continue;
            refresh(world,chunk,x,z,get(x,z));
            fresh--;
        }
        for (int probe = 0; probe < Math.min(96, size * size) && fresh > 0; probe++) {
            scan = (scan + 1) % (size * size);
            int x = cx + scan % size - d, z = cz + scan / size - d, i = index(x, z);
            HorizonTile previous = get(x, z);
            if (previous != null && (old == 0 || frame - refreshed[i] < 90)) continue;
            WorldChunk chunk = manager.getWorldChunk(x, z, false);
            if (chunk == null || !chunk.hasHeightmap(Heightmap.Type.MOTION_BLOCKING)) continue;
            if (previous == null) fresh--; else old--;
            refresh(world,chunk,x,z,previous);
        }
    }

    private void refresh(ClientWorld world, WorldChunk chunk, int x, int z, HorizonTile previous) {
        int i = index(x,z);
        refreshed[i] = frame;
        HorizonTile tile = sample(world, chunk, x, z);
        if (tile.same(previous)) return;
        if (previous == null) remove(i);
        tiles[i] = tile;
        if (syncDetail(i) || !wants(tile)) remove(i);
        distant.remember(tile);
        distant.invalidate(x,z);
        changed = true;
        if (wants(tile)) enqueue(i);
        edge(x + 1, z); edge(x - 1, z); edge(x, z + 1); edge(x, z - 1);
    }

    private void edge(int x, int z) {
        if (wants(get(x, z))) pending.add(index(x, z));
    }

    private HorizonTile sample(ClientWorld world, WorldChunk chunk, int x, int z) {
        HorizonTile tile = new HorizonTile(x, z);
        Heightmap map = chunk.getHeightmap(Heightmap.Type.MOTION_BLOCKING);
        int bottom = world.getBottomY();
        java.util.function.IntPredicate air = y -> chunk.getBlockState(cursor.setY(y)).isAir();
        for (int v = 0; v < HorizonTile.SIZE; ++v) for (int u = 0; u < HorizonTile.SIZE; ++u) {
            int h = map.get(u, v);
            if (h <= bottom) continue;
            cursor.set(x * 16 + u, h - 1, z * 16 + v);
            BlockState state = chunk.getBlockState(cursor);
            if (state.isAir()) continue;
            int color = palette.color(state, chunk, world, cursor);
            boolean leaves = state.isIn(BlockTags.LEAVES);
            int base = leaves ? h - 1 : !state.getFluidState().isEmpty() ? h : HorizonTile.underside(h, bottom, air);
            if (base == h) {
                tile.put(u, v, h, color, 0, HorizonTile.EMPTY, 0);
                wall(tile, chunk, world, u, v, h, bottom, state, false);
                continue;
            }
            BlockState surface = state;
            int floor = HorizonTile.EMPTY, ground = 0;
            // Giant spruce, jungle trees and overhangs can all exceed 20 blocks.
            // A finite look-down cap left holes under the crown in oblique views.
            for (int y = base - 1; y >= bottom; y--) {
                if (chunk.getSection(world.getSectionIndex(y)).isEmpty()) {
                    y &= ~15;
                    continue;
                }
                state = chunk.getBlockState(cursor.setY(y));
                if (state.isAir()) continue;
                if (leaves && state.isIn(BlockTags.LEAVES)) {
                    if (y == base - 1) base = y;
                } else if (state.isOpaque() || !state.getFluidState().isEmpty() || state.isIn(BlockTags.LEAVES)) {
                    floor = y + 1;
                    ground = palette.color(state, chunk, world, cursor);
                    break;
                }
            }
            if (leaves) tile.put(u, v, floor, ground, base, h, color);
            else tile.overhang(u, v, floor, ground, base, h, color);
            if (floor != HorizonTile.EMPTY)
                wall(tile, chunk, world, u, v, floor, bottom, state, false);
            if (!leaves) wall(tile, chunk, world, u, v, h, base, surface, true);
        }
        return tile;
    }

    // Use the active resource pack, including its horizontal-face model.
    // Sample just below the local topsoil rather than presuming stone:
    // mesa, snow, timber and custom terrain can be completely different.
    // Never sample the floor under an overhang as part of its roof.
    private void wall(HorizonTile tile, WorldChunk chunk, ClientWorld world, int u, int v,
                      int height, int bottom, BlockState surface, boolean upper) {
        if (!surface.isOpaque() || !surface.getFluidState().isEmpty()) return;
        int cap = palette.side(surface, world, cursor.setY(height-1)), interior = cap;
        if (height - bottom > 2) {
            BlockState below = chunk.getBlockState(cursor.setY(Math.max(bottom, height-6)));
            if (below != surface && below.isOpaque() && below.getFluidState().isEmpty())
                interior = palette.side(below, world, cursor);
        }
        tile.wall(u, v, upper, cap, interior);
    }

    private boolean installed(int x, int z) {
        if (distant.resident(x,z)) return true;
        int dx = x-cx, dz = z-cz;
        if (dx*dx+dz*dz <= rd*rd) return true;
        HorizonTile tile = get(x,z);
        if (tile == null) return earlyDetail(x,z);
        return quads[index(x,z)] != 0 || (!wants(tile) && covered(x,z));
    }

    // Find the continuous visible radius in each direction, stopping at missing data.
    // Use the minimum over five rays so a path along a narrow strip cannot extend the entire horizon.
    private void measure() {
        double[] totals = new double[4];
        for (HorizonTile t : tiles) if (t != null && Math.abs(t.x - cx) <= rd && Math.abs(t.z - cz) <= rd)
            t.reflectance(totals);
        for (int i = 0; i < 3; i++)
            reflectance[i] = totals[3] == 0 ? 0 : (float)(Math.round(1024 * totals[i] / totals[3]) / 1024.);
        int start = Math.max(16, rd * 16);
        for (int i = 0; i < SECTORS; ++i) {
            int limit = Math.max(start, Math.max(LIMIT,DistantTerrain.radius) * 16 - 12);
            for (int j = -2; j <= 2 && limit > start; ++j) {
                double a = (i + j * .25) * (Math.PI * 2 / SECTORS);
                double dx = Math.cos(a), dz = Math.sin(a);
                for (int r = start; r < limit; r += 8) {
                    int x = (int)Math.floor(viewX + dx * r) >> 4, z = (int)Math.floor(viewZ + dz * r) >> 4;
                    HorizonTile tile = get(x, z);
                    if (distant.resident(x,z)) continue;
                    if (tile == null || (wants(tile) && quads[index(x,z)] == 0)
                            || (!inCache(tile) && !covered(x,z))) { limit = r; break; }
                }
            }
            ranges[i] = limit;
        }
    }

    void camera(float[] c) {
        if (!enabled || c.length < 128 || c[19] > .5f || ((int)c[32] & 1) == 0) return;
        c[52] = 16 * rd;
        System.arraycopy(reflectance, 0, c, 53, 3);
        System.arraycopy(ranges, 0, c, 104, SECTORS);
    }

    /** Photo radius and vertical reach can both differ from the live box. Re-evaluate cached
     * tiles in distance order against the actual detailed columns in this photograph. The
     * live resident set can omit a whole ring or still have a coarse surface at the same Y.
     * Cinema retains exact meshes along the full trajectory and never enters this method. */
    void capture(List<SceneSnapshot.Section> out) {
        if (!enabled || !export) return;
        int[] floor = new int[COUNT], ceiling = new int[COUNT];
        Arrays.fill(floor, Integer.MAX_VALUE);
        Arrays.fill(ceiling, Integer.MIN_VALUE);
        for (var section : out) {
            if (get(section.x(), section.z()) == null || section.count() == 0) continue;
            int i = index(section.x(), section.z());
            floor[i] = Math.min(floor[i], section.y() * 16);
            ceiling[i] = Math.max(ceiling[i], section.y() * 16 + 15);
        }
        var candidates = new java.util.ArrayList<HorizonTile>();
        for (int i = 0; i < COUNT; i++) {
            HorizonTile tile = tiles[i];
            if (inCache(tile) && tile.outside(floor[i], ceiling[i])) candidates.add(tile);
        }
        candidates.sort(java.util.Comparator.comparingInt(this::distance));
        if (staging == null) staging = HorizonTile.staging();
        int remaining = MAX_QUADS;
        for (HorizonTile tile : candidates) {
            int i = index(tile.x, tile.z);
            int count = tile.write(staging, this, floor[i], ceiling[i]);
            if (count == 0) continue;
            if (count > remaining) break;
            remaining -= count;
            ByteBuffer copy = ByteBuffer.allocateDirect(count * TerrainCodec.QUAD_BYTES).order(ByteOrder.nativeOrder());
            copy.put(staging).flip();
            out.add(new SceneSnapshot.Section(tile.x, KEY, tile.z, count, copy));
        }
        distant.capture(out,this);
    }
    int count() { return resident + distant.count(); }
    int faces() { return total + distant.faces(); }
    boolean pending() { return !pending.isEmpty() || distant.pending() || (!SpectralClient.reference && !updates.isEmpty()); }
}
