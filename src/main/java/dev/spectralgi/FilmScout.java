package dev.spectralgi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.WorldChunk;

/** Read-only location scouting for the film director. No synchronous chunk loads. */
final class FilmScout {
    private final ClientWorld world;
    private final BlockPos feet;
    private final BlockPos.Mutable pos = new BlockPos.Mutable();
    private final int view;

    private FilmScout(MinecraftClient client) {
        world = client.world;
        feet = client.player.getBlockPos();
        // Include loaded columns at the edge after crossing a chunk boundary.
        view = (Math.max(32, client.options.getClampedViewDistance()) + 4) * 16;
    }

    static String inspect(MinecraftClient client, Path out, String command, String[] args) {
        var scout = new FilmScout(client);
        if (command.equals("entities")) return scout.entities(client, args);
        int i = command.equals("find") ? 1 : 0;
        int radius = args.length > i ? Integer.parseInt(args[i]) : switch (command) {
            case "map" -> 24;
            case "floor" -> 20;
            default -> 96;
        };
        if (radius < 0) throw new IllegalArgumentException("Negative search radius");
        return switch (command) {
            case "map", "floor" -> scout.plan(out, Math.min(radius, scout.view), command);
            case "caverns" -> scout.caverns(radius);
            case "find" -> {
                if (args.length == 0) throw new IllegalArgumentException("find needs a block name");
                yield scout.find(args[0], radius);
            }
            default -> throw new IllegalArgumentException("Unknown scouting command " + command);
        };
    }

    private String entities(MinecraftClient client, String[] args) {
        double range = args.length > 0 ? Double.parseDouble(args[0]) : 64;
        if (!Double.isFinite(range) || range < 0) throw new IllegalArgumentException("Invalid entity range");
        var player = client.player;
        StringBuilder list = new StringBuilder();
        int count = 0;
        for (var e : world.getEntities()) {
            if (e == player || e.squaredDistanceTo(player) > range * range) continue;
            if (++count <= 24) list.append(String.format(Locale.ROOT, " %s(%.0f,%.0f,%.0f)",
                    Registries.ENTITY_TYPE.getId(e.getType()).getPath(), e.getX(), e.getY(), e.getZ()));
        }
        return "entities within " + range + ": " + count + list;
    }

    private String find(String name, int radius) {
        var id = Identifier.of(name);
        if (!Registries.BLOCK.containsId(id)) throw new IllegalArgumentException("Unknown block " + id);
        var hits = LoadedBlocks.search(world, feet, Registries.BLOCK.get(id), radius, Math.min(view, radius),
                BlockSearch.SCOUT_LIMIT, false);
        return "find " + name + ": " + hits.count() + " within " + radius + " blocks of "
                + feet.toShortString() + ":" + hits.positions();
    }

    // Both maps use the same axes and omit unloaded columns. A missing chunk
    // is not an empty cavern or a walkable floor.
    private String plan(Path out, int radius, String command) {
        boolean underground = command.equals("floor");
        int x0 = feet.getX(), z0 = feet.getZ();
        StringBuilder plan = new StringBuilder("origin " + feet.toShortString() + " radius " + radius
                + " (rows: z " + (z0 - radius) + ".." + (z0 + radius) + " north to south; columns: x "
                + (x0 - radius) + ".." + (x0 + radius) + " west to east)\n");
        StringBuilder room = new StringBuilder("headroom\n");
        for (int z = z0 - radius; z <= z0 + radius; z++) {
            WorldChunk chunk = null;
            for (int x = x0 - radius; x <= x0 + radius; x++) {
                if (x == x0 - radius || (x & 15) == 0)
                    chunk = world.getChunkManager().getWorldChunk(x >> 4, z >> 4, false);
                if (x == x0 && z == z0 || chunk == null) {
                    char mark = chunk == null ? '?' : '@';
                    plan.append(mark);
                    if (underground) room.append(mark);
                } else if (underground) {
                    var floor = floor(chunk, x, z);
                    plan.append(floor.height);
                    room.append(floor.clearance);
                } else plan.append(surface(chunk, x, z));
            }
            plan.append('\n');
            if (underground) room.append('\n');
        }
        if (underground) plan.append(room);
        try {
            Files.createDirectories(out);
            Files.writeString(out.resolve(command + ".txt"), plan);
        } catch (IOException e) {
            return command + " failed: " + e;
        }
        String size = (2 * radius + 1) + " x " + (2 * radius + 1);
        return out.getFileName() + (underground ? ": floor plan" : ": map of " + size + " columns")
                + " around " + feet.toShortString();
    }

    private char height(int y) {
        int d = y - feet.getY();
        return d > 9 ? '^' : d < -10 ? 'v' : d >= 0 ? (char)('0' + d) : (char)('a' - 1 - d);
    }

    private static char fluid(BlockState state) {
        return state.getFluidState().isIn(FluidTags.LAVA) ? '!' : '~';
    }

    private char surface(WorldChunk chunk, int x, int z) {
        int bottom = Math.max(world.getBottomY(), feet.getY() - 24);
        for (int y = Math.min(world.getTopY() - 1, feet.getY() + 48); y >= bottom; y--) {
            var state = chunk.getBlockState(pos.set(x, y, z));
            if (state.isAir() || state.isIn(BlockTags.LEAVES)) continue;
            if (!state.getFluidState().isEmpty()) return fluid(state);
            if (state.isIn(BlockTags.LOGS)) return 'T';
            if (!state.getCollisionShape(world, pos).isEmpty()) return height(y + 1);
        }
        return ' ';
    }

    private record Floor(char height, char clearance) {}

    private Floor floor(WorldChunk chunk, int x, int z) {
        // Nearest standing place within six blocks. Search lower first in a tie.
        for (int step = 0; step <= 12; step++) {
            int y = feet.getY() + (step % 2 == 0 ? step / 2 : -(step + 1) / 2);
            if (y <= world.getBottomY() || y + 1 >= world.getTopY()) continue;
            var at = chunk.getBlockState(pos.set(x, y, z));
            if (!at.getFluidState().isEmpty()) return new Floor(fluid(at), fluid(at));
            if (!at.getCollisionShape(world, pos).isEmpty()) continue;
            var below = chunk.getBlockState(pos.set(x, y - 1, z));
            if (below.getCollisionShape(world, pos).isEmpty() && below.getFluidState().isEmpty()) continue;
            if (!chunk.getBlockState(pos.set(x, y + 1, z)).getCollisionShape(world, pos).isEmpty()) continue;
            int free = 2;
            while (free < 10 && y + free < world.getTopY()
                    && chunk.getBlockState(pos.set(x, y + free, z)).getCollisionShape(world, pos).isEmpty()) free++;
            return new Floor(height(y), free > 9 ? '+' : (char)('0' + free));
        }
        return new Floor('#', '#');
    }

    /** A floor below Y=56 can have a roof up to 41 blocks higher. */
    private String caverns(int radius) {
        int range = Math.min(view, radius);
        long limit = (long)radius * radius;
        var halls = new Halls();
        for (int cx = (feet.getX() - range) >> 4; cx <= (feet.getX() + range) >> 4; cx++)
            for (int cz = (feet.getZ() - range) >> 4; cz <= (feet.getZ() + range) >> 4; cz++) {
                var chunk = world.getChunkManager().getWorldChunk(cx, cz, false);
                if (chunk == null) continue;
                for (int x = cx << 4; x < (cx << 4) + 16; x++) for (int z = cz << 4; z < (cz << 4) + 16; z++) {
                    long dx = x - feet.getX(), dz = z - feet.getZ();
                    if (dx * dx + dz * dz > limit) continue;
                    halls.column(x, z);
                    for (int y = Math.min(world.getTopY() - 1, Halls.TOP); y >= world.getBottomY(); y--) {
                        var state = chunk.getBlockState(pos.set(x, y, z));
                        if (!state.isAir()) halls.block(y, state.isOpaqueFullCube(world, pos));
                    }
                }
            }
        return "caverns within " + radius + " blocks of " + feet.toShortString() + ":" + halls.list();
    }

    /** Group eligible floors in eight-block cubes. Rank by the number of
     * floor cells in the 24 x 24 neighbourhood on the same layer. */
    static final class Halls {
        private static final int LAST_FLOOR = 55, MAX_AIR = 40;
        static final int TOP = LAST_FLOOR + MAX_AIR + 1;
        private record Cell(int x, int y, int z) {}
        private static final class Hall {
            final int x, y, z;
            int count, clearance, score, room;
            Hall(int x, int y, int z) { this.x = x; this.y = y; this.z = z; }

            boolean near(Hall h) {
                return Math.abs(x - h.x) < 32 && Math.abs(z - h.z) < 32 && Math.abs(y - h.y) < 16;
            }
        }

        private final HashMap<Cell, Hall> cells = new HashMap<>();
        private int x, z, roof;
        private boolean roofed;

        void column(int x, int z) {
            this.x = x;
            this.z = z;
            roofed = false;
        }

        // Visit only non-air blocks, in descending Y order.
        void block(int y, boolean opaque) {
            int space = roof - y - 1;
            if (opaque && roofed && y <= LAST_FLOOR && space >= 5 && space <= MAX_AIR) {
                var cell = new Cell(x >> 3, y >> 3, z >> 3);
                Hall hall = cells.computeIfAbsent(cell, k -> new Hall(x, y + 1, z));
                hall.count++;
                hall.clearance += space;
            }
            roofed = opaque;
            roof = y;
        }

        String list() {
            var candidates = new ArrayList<Hall>(cells.size());
            cells.forEach((key, hall) -> {
                int score = 0, room = 0;
                for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                    var neighbour = cells.get(new Cell(key.x + dx, key.y, key.z + dz));
                    if (neighbour == null) continue;
                    score += neighbour.count;
                    room += neighbour.clearance;
                }
                hall.score = score;
                hall.room = room / score;
                candidates.add(hall);
            });
            candidates.sort(Comparator.comparingInt((Hall h) -> h.score).reversed()
                    .thenComparingInt(h -> h.x).thenComparingInt(h -> h.z).thenComparingInt(h -> h.y));
            var kept = new ArrayList<Hall>();
            var list = new StringBuilder();
            for (var h : candidates) {
                if (kept.stream().anyMatch(h::near)) continue;
                kept.add(h);
                list.append(" [").append(h.x).append(',').append(h.y).append(',').append(h.z)
                        .append(" floor ").append(h.score).append(" headroom ").append(h.room).append(']');
                if (kept.size() >= 10) break;
            }
            return list.toString();
        }
    }
}
