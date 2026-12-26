package dev.spectralgi;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Run with tools/qa/archive/run.py. Never opens a save through Minecraft. */
public final class ArchiveTest {
    static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }

    public static void main(String[] args) throws Exception {
        inspect(Path.of(args[0]), Integer.parseInt(args[1]), Integer.parseInt(args[2]),
                Integer.parseInt(args[3]), Integer.parseInt(args[4]),args.length>5);
    }

    static int drain(TerrainArchive archive) throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        int tiles = 0;
        while (archive.pending()) {
            check(System.nanoTime()<deadline,"worker did not finish");
            var batch = archive.poll();
            if (batch == null) Thread.sleep(1);
            else tiles += batch.length;
        }
        return tiles;
    }

    static void inspect(Path path, int cx, int cz, int radius, int minimum, boolean fixture) throws Exception {
        long time = System.nanoTime();
        Set<Long> seen = new HashSet<>();
        int blocks = 0, biomes = 0, water = 0, shallow = 0;
        try (var archive = new TerrainArchive(path,-64,384,radius)) {
            archive.center(cx,cz);
            while (archive.pending()) {
                check(System.nanoTime()-time < TimeUnit.SECONDS.toNanos(60),"worker stalled");
                StoredSurface[] group = archive.poll();
                if (group == null) { Thread.sleep(1); continue; }
                for (var t : group) {
                    check(seen.add((long)t.x << 32 | (t.z & 0xffffffffL)),"duplicate tile");
                    for (int i = 0; i < 256; ++i) {
                        if (t.height[i] == HorizonTile.EMPTY) continue;
                        check(t.height[i] > -64 && t.height[i] <= 320, "height");
                        check(t.blocks[i] != null, "block name");
                        if (fixture) {
                            int h = 125 + i % 3;
                            var roof = t.roofs == null ? null : t.roofs[i];
                            int base = i == 1 ? 64 : i % 11 == 0 ? 80 : -1;
                            if (base >= 0) check(roof != null && roof.base() == base && roof.height() == base+1
                                    && roof.block().equals("minecraft:granite"), "missing separated deck");
                            else check(roof == null,"unsupported roof");
                            if (i == 2) {
                                check(t.height[i] == 113, "deck over unknown section");
                                check("minecraft:granite".equals(t.blocks[i]), "lost deck material");
                                check(t.depth[i] == 0 && t.floors[i] == null, "unknown water underneath");
                                ++blocks;
                                continue;
                            }
                            // Ground, colour and water depth survive both deck heights.
                            check(t.x==-1 && t.z==-1 && t.height[i]==h-64,"padding or coordinates");
                            String type=i%5==0 ? "sand" : "water";
                            check(t.blocks[i].equals("minecraft:"+type),"palette stride");
                            int index=((h-1)>>2&3)*16+(i>>6)*4+(i%16)/4;
                            var names=new String[]{"plains","desert","forest"};
                            check(t.biomes[i].equals("minecraft:"+names[index%3]),"biome position");
                            int depth = switch (i) {
                                case 11 -> 24;
                                case 22, 33, 44 -> 0;
                                case 88 -> 1;
                                default -> i%5 == 0 ? 0 : 2;
                            };
                            check(t.depth[i] == depth, "water depth at "+i+" was "+t.depth[i]);
                            check(depth == 0 ? t.floors[i] == null : "minecraft:stone".equals(t.floors[i]),
                                    "ocean floor at "+i);
                        }
                        ++blocks;
                        if (t.biomes[i] != null) ++biomes;
                        if (t.blocks[i].equals("minecraft:water")) {
                            ++water;
                            if (t.floors[i] != null) ++shallow;
                        }
                    }
                }
            }
            check(archive.errors() == (fixture?1:0),"archive errors " + archive.errors());
            if (fixture) {
                check(seen.size()==1 && blocks==256,"malformed or incomplete chunk accepted");
                archive.discarded(-1,-1);
                archive.center(512,512);
                check(drain(archive)==0,"teleport leaked geometry");
                archive.center(cx,cz);
                check(drain(archive)==1,"lost group on return");
                archive.discarded(255,-1); // different group, same slot
                archive.center(cx+4,cz);
                check(drain(archive)==0,"stale batch removed new owner");
            }
        }
        System.out.printf("%d tiles %d blocks %d biomes %d water %d resolved floors in %.3f s%n",
                seen.size(),blocks,biomes,water,shallow,(System.nanoTime()-time)*1.e-9);
        check(seen.size() >= minimum && (minimum == 0 || biomes > 0),"empty archive");
    }
}
