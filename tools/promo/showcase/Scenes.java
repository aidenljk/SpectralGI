import java.util.*;

/**
 * The showcase scenes: built in code (Voxel), lit by a sun / moon placed freely, and their camera moves (Track).
 * Coordinates are world blocks near the origin (floating origin 0).
 */
final class Scenes {
    /** One scene: blocks, light, exposure, job overrides and its shots. */
    static final class Def {
        final String name, title;
        final Voxel w = new Voxel();
        double[] toSun = {0, 1, 0};     // direction towards the sun (normalised later); below the horizon at night: the moon is -toSun
        float daylight = 1, moon = 0, time = 400;
        float[] sky = {.1878f, .3864f, 1f};
        float exposure = .4f;
        int frameSeconds = 16;           // final render time per 2560x1440 frame (render-shot.ps1): 16x the 640x360 preview
                                         // budget that was seen clean under RR (render-shot.ps1 -Preview -Seconds n)
        int grass = 0x91BD59, foliage = 0x77AB2F, water = 0x3F76E4;
        final Map<String, String> job = new LinkedHashMap<>();
        final Map<String, Track> shots = new LinkedHashMap<>();
        final Map<String, double[]> stillTimes = new HashMap<>();   // per shot (seconds); default start / middle / end
        Def(String name, String title) { this.name = name; this.title = title; }
        Def sunFrom(double azimuthDeg, double elevationDeg) {   // azimuth: 0 = from +z (south), 90 = from -x (west)
            double a = Math.toRadians(azimuthDeg), e = Math.toRadians(elevationDeg);
            toSun = new double[]{-Math.sin(a) * Math.cos(e), Math.sin(e), Math.cos(a) * Math.cos(e)};
            return this;
        }
    }

    static List<String> names() { return List.of("cathedral", "lagoon", "harbor", "grotto", "sakura"); }

    static Def build(String name) {
        return switch (name) {
            case "cathedral" -> cathedral();
            case "lagoon" -> lagoon();
            case "harbor" -> harbor();
            case "grotto" -> grotto();
            case "sakura" -> sakura();
            default -> throw new IllegalArgumentException("unknown scene " + name);
        };
    }

    // ------------------------------------------------------------------ helpers
    /** inside a pointed arch of half span hs and arc radius r (>= hs), u from the centre line, v above the spring */
    static boolean arch(double u, double v, double hs, double r) {
        if (Math.abs(u) > hs) return false;
        if (v < 0) return true;
        double a = u - (-hs + r), b = u - (hs - r);
        return a * a + v * v <= r * r && b * b + v * v <= r * r;
    }

    static double hash(int x, int y, int z, int seed) {
        long h = x * 374761393L + y * 668265263L + z * 2147483647L + seed * 1442695040888963407L;
        h = (h ^ (h >>> 13)) * 1274126177L;
        h ^= h >>> 16;
        return (h & 0xffffff) / (double) 0x1000000;
    }

    /** smooth value noise in [0, 1) */
    static double noise(double x, double z, int seed) {
        int ix = (int) Math.floor(x), iz = (int) Math.floor(z);
        double fx = x - ix, fz = z - iz, sx = fx * fx * (3 - 2 * fx), sz = fz * fz * (3 - 2 * fz);
        double a = hash(ix, 0, iz, seed), b = hash(ix + 1, 0, iz, seed), c = hash(ix, 0, iz + 1, seed), d = hash(ix + 1, 0, iz + 1, seed);
        return (a + (b - a) * sx) + ((c + (d - c) * sx) - (a + (b - a) * sx)) * sz;
    }
    static double fbm(double x, double z, int octaves, int seed) {
        double s = 0, amp = .5, f = 1;
        for (int o = 0; o < octaves; ++o) { s += amp * noise(x * f, z * f, seed + 17 * o); f *= 2; amp *= .5; }
        return s / (1 - Math.pow(.5, octaves));
    }

    static final String[] RAINBOW = {"red", "orange", "yellow", "lime", "green", "cyan", "light_blue", "blue", "purple", "magenta"};

    // ------------------------------------------------------------------ 1. cathedral
    /**
     * Gothic nave along x (west end x = -1: rose window), floor y 63, nave z -7..7 under a pointed vault (spring 88,
     * apex ~99), arcades of pointed arches at z = +-8 to the side aisles (z +-9..14, outer walls z = +-15 with lancets),
     * clerestory lancets above the arcades, apse with tall windows at the east end. Low sun from the west-south-west
     * through the rose window and the south windows; haze shows the coloured shafts.
     */
    static Def cathedral() {
        Def d = new Def("cathedral", "Cathedral of Light");
        Voxel w = d.w;
        int x0 = -1, x1 = 65, floorY = 63;
        // ground around (bounce light through the windows)
        for (int x = -70; x <= 130; ++x) for (int z = -90; z <= 90; ++z) w.set(x, 62, z, "grass_block");
        // shell: outer walls, roof mass
        w.fill(x0, floorY, -15, x1, 104, 15, "stone_bricks");
        // open sky above the aisle roofs (y 76..77): the clerestory windows look out over them
        w.fill(x0, 78, 9, x1, 104, 15, "air");
        w.fill(x0, 78, -15, x1, 104, -9, "air");
        w.fill(x0, 78, 9, x1, 78, 15, "deepslate_tile_slab");
        w.fill(x0, 78, -15, x1, 78, -9, "deepslate_tile_slab");
        // nave interior + vault
        double hs = 8, r = 12;
        for (int x = x0 + 1; x < x1; ++x) for (int z = -7; z <= 7; ++z) for (int y = floorY + 1; y <= 101; ++y) {
            if (y < 88 || arch(z + .5 - .5, y + .5 - 88, hs - .5, r)) w.set(x, y, z, "air");
        }
        // aisles (flat ribbed ceiling at y 76)
        w.fill(x0 + 1, floorY + 1, 9, x1 - 1, 75, 14, "air");
        w.fill(x0 + 1, floorY + 1, -14, x1 - 1, 75, -9, "air");
        // arcade walls at z = +-8: pillars every 8, pointed arches between (spring 71, half span 3, apex ~75.6)
        for (int side : new int[]{-8, 8}) {
            for (int x = x0 + 1; x < x1; ++x) {
                int bay = Math.floorMod(x, 8);
                double u = bay - 3.5;          // arch centre between pillars at x = 8k
                for (int y = floorY + 1; y <= 76; ++y) {
                    boolean open = bay != 0 && arch(u, y + .5 - 71, 3.5, 5.5);
                    if (open) w.set(x, y, side, "air");
                }
            }
        }
        // pillars: 2 x 2 clusters on the arcade line, base and capital
        for (int px = 0; px <= 64; px += 8) for (int side : new int[]{-8, 8}) {
            int zz = side < 0 ? -9 : 8;
            w.fill(px - 1, floorY + 1, zz, px, 87, zz + 1, "stone_bricks");
            w.fill(px - 1, floorY + 1, zz, px, floorY + 1, zz + 1, "polished_andesite");
            w.fill(px - 1, 76, zz, px, 76, zz + 1, "chiseled_stone_bricks");
            // shafts on the nave side up to the vault spring
            int face = side < 0 ? -7 : 7;
            w.fill(px - 1, floorY + 1, face, px, 88, face, "polished_andesite");
            w.fill(px - 1, 88, face, px, 88, face, "chiseled_stone_bricks");
        }
        // transverse vault ribs above every pillar
        for (int px = 0; px <= 64; px += 8) for (int z = -7; z <= 7; ++z) for (int y = 88; y <= 101; ++y) {
            boolean in = arch(z, y + .5 - 88, hs - .5, r), above = arch(z, y + 1.5 - 88, hs - .5, r);
            if (in && !above) { w.set(px - 1, y, z, "polished_andesite"); w.set(px, y, z, "polished_andesite"); }
        }
        // floor: light stone with dark inlays, a deep red carpet down the middle
        for (int x = x0 + 1; x < x1; ++x) for (int z = -14; z <= 14; ++z) {
            String b = ((x + 64) / 2 + (z + 64) / 2) % 2 == 0 ? "polished_diorite" : "calcite";
            if (Math.abs(z) == 7 || Math.abs(z) == 8) b = "polished_deepslate";
            w.set(x, floorY, z, b);
        }
        for (int x = x0 + 4; x < x1 - 8; ++x) for (int z = -1; z <= 1; ++z) w.set(x, floorY + 1, z, "red_carpet");
        // clerestory lancets in the nave walls (y 77..87) per bay, open (unglazed)
        for (int bay = 0; bay < 8; ++bay) {
            int cx = 8 * bay + 4;
            for (int side : new int[]{-8, 8}) for (int dx = -2; dx <= 1; ++dx) for (int y = 77; y <= 88; ++y)
                if (arch(dx + .5, y + .5 - 84, 2, 3.2)) w.set(cx + dx, y, side, "air");      // open: sun shafts in the fog stay clean
                // (light through glass into fog is a volume caustic: confetti noise at video budgets, see the devlog)
        }
        // aisle lancets in the outer walls (y 65..74)
        for (int bay = 0; bay < 8; ++bay) {
            int cx = 8 * bay + 4;
            String c = RAINBOW[(bay + 3) % RAINBOW.length];
            for (int side : new int[]{-15, 15}) for (int dx = -2; dx <= 1; ++dx) for (int y = 65; y <= 75; ++y)
                if (arch(dx + .5, y + .5 - 71, 2, 3.2)) w.set(cx + dx, y, side, c + "_stained_glass");
        }
        // rose window in the west wall: centre (y 84, z 0), radius 7: petals by sector, tracery ring and spokes
        for (int z = -7; z <= 7; ++z) for (int y = 77; y <= 91; ++y) {
            double dz = z, dy = y + .5 - 84.5 + .5, rr = Math.sqrt(dz * dz + dy * dy);
            if (rr > 7.2) continue;
            double ang = (Math.toDegrees(Math.atan2(dy, dz)) + 360) % 360;
            String b;
            if (rr < 1.6) b = "yellow_stained_glass";
            else if (rr > 6.4) b = "chiseled_stone_bricks";
            else if (rr > 3.6 && rr < 4.4) b = "stone_bricks";
            else {
                int sector = (int) (ang / 30);
                double edge = ang - sector * 30;
                if (rr > 2 && (edge < 3.5 || edge > 26.5)) b = "stone_bricks";
                else b = (rr < 4 ? RAINBOW[(sector + 5) % 10] : RAINBOW[sector % 10]) + "_stained_glass";
            }
            w.set(x0, y, z, b);
        }
        // three lancets below the rose and portal
        for (int cz : new int[]{-4, 0, 4}) for (int dz = -1; dz <= 1; ++dz) for (int y = 66; y <= 75; ++y)
            if (arch(dz, y + .5 - 72, 1.5, 2.5)) w.set(x0, y, cz + dz, (cz == 0 ? "light_blue" : "magenta") + "_stained_glass");
        // apse (east end): three tall lancets, altar, steps
        for (int cz : new int[]{-4, 0, 4}) for (int dz = -1; dz <= 1; ++dz) for (int y = 70; y <= 92; ++y)
            if (arch(dz, y + .5 - 87, 1.5, 2.5)) w.set(x1, y, cz + dz, (cz == 0 ? "yellow" : "orange") + "_stained_glass");
        w.fill(x1 - 8, floorY + 1, -7, x1 - 1, floorY + 1, 7, "polished_deepslate");
        w.fill(x1 - 6, floorY + 2, -6, x1 - 1, floorY + 2, 6, "polished_deepslate");
        w.fill(x1 - 4, floorY + 3, -2, x1 - 3, floorY + 3, 2, "gold_block");
        // hanging lanterns along the nave (two rows), chains from the vault
        for (int bay = 0; bay < 8; ++bay) for (int z : new int[]{-4, 4}) {
            int lx = 8 * bay + 4;
            int top = 88;
            while (top < 101 && arch(z, top + 1.5 - 88, hs - .5, r)) ++top;
            for (int y = 79; y <= top; ++y) w.set(lx, y, z, "chain");
            w.set(lx, 78, z, "lantern[hanging=true]");
        }
        // pews (dark oak stairs facing the altar) in both halves of the nave
        for (int x = 6; x < 52; x += 2) for (int z = -6; z <= 6; ++z) if (Math.abs(z) >= 2) w.set(x, floorY + 1, z, "dark_oak_stairs[facing=west]");

        d.sunFrom(28, 50);            // from the south-south-west: shafts through the south clerestory across the nave
        d.exposure = 1.6f;
        d.frameSeconds = 32;
        d.job.put("dispersion", "false");
        d.job.put("strict", "false"); d.job.put("clampRadiance", "6");   // fireflies of sun light through stained glass (caustic paths)
        d.job.put("fogDensity", "0.012"); d.job.put("fogHeight", "100"); d.job.put("fogFalloff", "6"); d.job.put("fogAnisotropy", "0.55");
        Track nave = new Track();      // from the entrance towards the altar, rising slightly; shafts cross from the upper right
        nave.moveLooking(0, 8, 1, new double[]{3, 66.8, 0.5}, new double[]{28, 69.5, 0.5}, new double[]{64, 74, 0.5}, new double[]{64, 77, 0.5}, 72, 68);
        d.shots.put("nave", nave);
        return d;
    }

    // ------------------------------------------------------------------ 2. lagoon
    /** sea floor height (top sand block) of the lagoon at (x, z) */
    /** distance from (x, z) to the segment (ax, az) - (bx, bz) */
    static double segDist(double x, double z, double ax, double az, double bx, double bz) {
        double dx = bx - ax, dz = bz - az, t = Math.max(0, Math.min(1, ((x - ax) * dx + (z - az) * dz) / (dx * dx + dz * dz)));
        return Math.hypot(x - ax - t * dx, z - az - t * dz);
    }

    static int lagoonFloor(int x, int z) {
        double r = Math.sqrt(x * x + z * z);
        double n = fbm(x / 26.0, z / 26.0, 4, 7), ripple = fbm(x / 4.0, z / 4.0, 2, 9);
        double rn = r + 9 * (fbm(x / 17.0 + 50, z / 17.0, 3, 11) - .5);   // irregular shore lines
        double island = 66 - Math.max(0, rn - 9) * .3;              // island: 66 at the centre, gentle beach (r ~ 19), slope to the shelf
        double shelf = 55.2 + 2.6 * (n - .5) + .7 * (ripple - .5) - Math.max(0, r - 85) * .2;   // reef shelf ~7 m deep, deeper offshore
        return (int) Math.floor(Math.max(Math.max(island, shelf), 40));
    }

    /**
     * Tropical lagoon: an island (sand beach, grass, palms) in turquoise warm-ocean water over a sand shelf ~7 m deep with
     * coral mounds (blocks, fans, plants, sea pickles), seagrass meadows and kelp; deeper water to the horizon. High sun:
     * caustics on the sand and light shafts in the water.
     */
    static Def lagoon() {
        Def d = new Def("lagoon", "Lagoon");
        Voxel w = d.w;
        int sea = 62, R = 330;
        d.water = 0x43D5EE; d.grass = 0x59C93C; d.foliage = 0x30BB0B;
        String[] warm = {"brain", "fire", "horn", "brain", "fire", "horn", "bubble"};
        for (int x = -R; x <= R; ++x) for (int z = -R; z <= R; ++z) {
            if (x * x + z * z > R * R) continue;
            int top = lagoonFloor(x, z);
            boolean near = Math.abs(x) < 120 && Math.abs(z) < 120;
            for (int y = top - (near ? 3 : 0); y <= top; ++y) w.set(x, y, z, "sand");
            if (top >= sea + 1) {          // island above the water
                double r = Math.sqrt(x * x + z * z);
                if (top >= 65) { w.set(x, top, z, "grass_block"); w.set(x, top - 1, z, "dirt"); }
                else if (hash(x, 0, z, 3) < .12) w.set(x, top, z, "sandstone");
            }
            for (int y = top + 1; y <= sea; ++y) w.set(x, y, z, "water");
            if (!near || top >= sea - 2) continue;
            double r = Math.sqrt(x * x + z * z), h = hash(x, top, z, 5);
            double meadow = fbm(x / 14.0 - 40, z / 14.0, 3, 23);
            if (r > 30 && meadow > .68 && h < .3) {           // seagrass meadows in patches
                if (h < .12) { w.set(x, top + 1, z, "tall_seagrass[half=lower]"); w.set(x, top + 2, z, "tall_seagrass[half=upper]"); }
                else w.set(x, top + 1, z, "seagrass");
            } else if (r > 70 && h > .992) {                    // kelp offshore
                int kh = top + 3 + (int) (hash(x, 1, z, 6) * (sea - top - 4));
                for (int y = top + 1; y < kh; ++y) w.set(x, y, z, "kelp_plant");
                w.set(x, kh, z, "kelp[age=20]");
            }
        }
        // coral mounds: clusters of blocks, dressed with fans, plants and sea pickles
        for (int i = 0; i < 140; ++i) {
            double a = hash(i, 0, 1, 61) * 2 * Math.PI, rr = 22 + Math.sqrt(hash(i, 1, 1, 61)) * 62;
            int cx = (int) Math.round(Math.cos(a) * rr), cz = (int) Math.round(Math.sin(a) * rr), base = lagoonFloor(cx, cz);
            if (base >= sea - 3 || segDist(cx, cz, -60, 30, -52, 0) < 3) continue;   // keep the reef shot's lane clear
            String t0 = warm[(int) (hash(i, 2, 1, 61) * warm.length)], t1 = warm[(int) (hash(i, 3, 1, 61) * warm.length)];
            double sx = 1.2 + hash(i, 4, 1, 61) * 2.2, sy = 1.2 + hash(i, 5, 1, 61) * 2.4, sz = 1.2 + hash(i, 6, 1, 61) * 2.2;
            for (int x = cx - 4; x <= cx + 4; ++x) for (int z = cz - 4; z <= cz + 4; ++z) for (int y = base + 1; y <= Math.min(sea - 2, base + 5); ++y) {
                double dx = (x - cx) / sx, dy = (y - base - .5) / sy, dz = (z - cz) / sz;
                double bump = .25 * (hash(x, y, z, 62) - .5);
                if (dx * dx + dy * dy + dz * dz <= 1 + bump) w.set(x, y, z, (hash(x, y, z, 63) < .5 ? t0 : t1) + "_coral_block");
            }
            for (int x = cx - 4; x <= cx + 4; ++x) for (int z = cz - 4; z <= cz + 4; ++z) {
                int y = base + 6;
                while (y > base && w.get(x, y, z) != null && !w.get(x, y, z).startsWith("water")) --y;
                // y: the highest non-water block at or below base + 6
                int topY = -1;
                for (int yy = Math.min(sea - 2, base + 6); yy > base; --yy) { String b2 = w.get(x, yy, z); if (b2 != null && b2.endsWith("_coral_block")) { topY = yy; break; } }
                if (topY < 0 || topY + 1 > sea - 1) continue;
                double hh = hash(x, topY, z, 64);
                String t = hash(x, topY, z, 65) < .5 ? t0 : t1;
                if (hh < .35) w.set(x, topY + 1, z, t + "_coral_fan[waterlogged=true]");
                else if (hh < .6) w.set(x, topY + 1, z, t + "_coral[waterlogged=true]");
                else if (hh < .7) w.set(x, topY + 1, z, "sea_pickle[pickles=" + (2 + (int) (hh * 50) % 3) + ",waterlogged=true]");
            }
        }
        // rocks on the shelf
        for (int i = 0; i < 18; ++i) {
            double a = hash(i, 0, 0, 41) * 2 * Math.PI, rr = 26 + hash(i, 1, 0, 41) * 50;
            int cx = (int) (Math.cos(a) * rr), cz = (int) (Math.sin(a) * rr), base = lagoonFloor(cx, cz);
            w.ellipsoid(cx + .5, base + .5, cz + .5, 1.6 + hash(i, 2, 0, 41) * 2, 1.2 + hash(i, 3, 0, 41) * 1.5, 1.6 + hash(i, 4, 0, 41) * 2,
                    hash(i, 5, 0, 41) < .5 ? "andesite" : "mossy_cobblestone");
        }
        // palms: leaning jungle-log trunks, drooping star crowns of jungle leaves
        int[][] palms = {{-4, 2, 0}, {5, -3, 1}, {1, 7, 2}, {-8, -6, 3}, {9, 5, 4}, {-11, 4, 5}};
        for (int[] p : palms) {
            int px = p[0], pz = p[1], base = lagoonFloor(px, pz) + 1;
            double lean = hash(p[2], 0, 0, 51) * 2 * Math.PI, height = 7 + (int) (hash(p[2], 1, 0, 51) * 4);
            double tx = px, tz = pz;
            for (int y = 0; y < height; ++y) {
                double off = .06 * y * y / height;
                tx = px + Math.cos(lean) * off * 3; tz = pz + Math.sin(lean) * off * 3;
                w.set((int) Math.floor(tx + .5), base + y, (int) Math.floor(tz + .5), "jungle_log");
            }
            int cx = (int) Math.floor(tx + .5), cz = (int) Math.floor(tz + .5), cy = base + (int) height;
            w.set(cx, cy, cz, "jungle_leaves[persistent=true]");
            for (int arm = 0; arm < 7; ++arm) {
                double aa = arm * 2 * Math.PI / 7 + hash(p[2], 2, arm, 51);
                for (int s2 = 1; s2 <= 5; ++s2) {
                    int ax = cx + (int) Math.round(Math.cos(aa) * s2), az = cz + (int) Math.round(Math.sin(aa) * s2);
                    int ay = cy - (s2 * s2) / 8;
                    w.set(ax, ay, az, "jungle_leaves[persistent=true]");
                }
            }
            w.set(cx, cy + 1, cz, "jungle_leaves[persistent=true]");
            if (p[2] % 2 == 0) w.set(cx + 1, cy - 1, cz, "cocoa[age=2,facing=west]");
        }
        // a small wooden jetty from the beach
        for (int x = 15; x <= 30; ++x) {
            for (int z = -1; z <= 1; ++z) w.set(x, sea + 1, z, "oak_slab[type=bottom]");
            if (x % 4 == 3) for (int z : new int[]{-1, 1}) { for (int y = lagoonFloor(x, z) + 1; y <= sea; ++y) w.set(x, y, z, "oak_log"); w.set(x, sea + 2, z, "oak_fence"); }
        }
        w.set(30, sea + 3, -1, "lantern"); w.set(30, sea + 3, 1, "lantern");

        d.sunFrom(35, 62);
        d.exposure = .32f;
        d.frameSeconds = 16;          // the reef shot (under water) gets three times that (Showcase.build)
        d.job.put("waterDispersion", "false");
        d.job.put("waterTurbidity", "0.014");
        // under water: a glide along the reef ring (island off to the side), mid-water, 3 m above the sand
        Track reef = new Track();
        reef.moveLooking(0, 8, 1, new double[]{-60, 58.8, 30}, new double[]{-52, 59.4, 0}, new double[]{-50, 56, 2}, new double[]{-40, 57.5, -28}, 76, 72);
        d.shots.put("reef", reef);
        // aerial: descending towards the island over the reef
        Track aerial = new Track();
        aerial.moveLooking(0, 8, 1, new double[]{-74, 98, 74}, new double[]{-38, 76, 38}, new double[]{0, 58, 0}, new double[]{0, 63, 0}, 58, 58);
        d.shots.put("aerial", aerial);
        return d;
    }

    // ------------------------------------------------------------------ 3. harbor at night
    static int harborGround(int x, int z) {
        // land to the north (z < -18) rising into hills, a rocky breakwater to the lighthouse, sea floor elsewhere
        double n = fbm(x / 30.0, z / 30.0, 4, 71);
        double land = 63 + (-18 - z) * .35 + 10 * (n - .4);
        double sea = 52 + 4 * (n - .5);
        double g = z < -14 ? Math.max(land, sea) : sea;
        double bx = x - 26, bz = z - 30, brk = Math.sqrt(bx * bx + bz * bz);
        if (brk < 6) g = Math.max(g, 63.5 - brk * .2);          // lighthouse rock
        if (Math.abs(x - 26 + (z - 30) * .0) < 2.5 && z > -18 && z < 30) g = Math.max(g, 62 + .6 * hash(x, 0, z, 72));   // breakwater
        return (int) Math.floor(g);
    }

    static void house(Voxel w, int x0, int y0, int z0, int sx, int sz, int h, String wall, String roof, boolean lit) {
        w.fill(x0, y0, z0, x0 + sx - 1, y0 + h - 1, z0 + sz - 1, wall);
        w.fill(x0 + 1, y0 + 1, z0 + 1, x0 + sx - 2, y0 + h - 1, z0 + sz - 2, "air");
        w.fill(x0, y0, z0, x0 + sx - 1, y0, z0 + sz - 1, "spruce_planks");
        for (int c : new int[]{0, sx - 1}) for (int e : new int[]{0, sz - 1}) w.fill(x0 + c, y0, z0 + e, x0 + c, y0 + h - 1, z0 + e, "stripped_spruce_log");
        // windows (lit from inside)
        for (int x = x0 + 2; x < x0 + sx - 2; x += 3) for (int z : new int[]{z0, z0 + sz - 1}) w.fill(x, y0 + 2, z, x, y0 + 3, z, "glass_pane");
        for (int z = z0 + 2; z < z0 + sz - 2; z += 3) for (int x : new int[]{x0, x0 + sx - 1}) w.fill(x, y0 + 2, z, x, y0 + 3, z, "glass_pane");
        if (lit) { w.set(x0 + sx / 2, y0 + h - 1, z0 + sz / 2, "shroomlight"); w.set(x0 + sx / 2, y0 + h - 2, z0 + sz / 2, "lantern[hanging=true]"); w.set(x0 + 1, y0 + 1, z0 + 1, "lantern"); w.set(x0 + sx - 2, y0 + 1, z0 + sz - 2, "lantern"); }
        // gable roof along x
        for (int k = 0; k <= sz / 2; ++k) {
            w.fill(x0 - 1, y0 + h + k, z0 - 1 + k, x0 + sx, y0 + h + k, z0 - 1 + k, roof + "[facing=south]");
            w.fill(x0 - 1, y0 + h + k, z0 + sz - k, x0 + sx, y0 + h + k, z0 + sz - k, roof + "[facing=north]");
            if (z0 + k <= z0 + sz - 1 - k) { w.fill(x0, y0 + h + k, z0 + k, x0, y0 + h + k, z0 + sz - 1 - k, wall); w.fill(x0 + sx - 1, y0 + h + k, z0 + k, x0 + sx - 1, y0 + h + k, z0 + sz - 1 - k, wall); }
        }
    }

    /**
     * A fishing harbour at night: a hillside village with lit windows, a long pier with lanterns, a boathouse on stilts, a
     * striped lighthouse on a rocky breakwater, calm sea; the moon low behind the lighthouse lays a glitter path on the water.
     */
    static Def harbor() {
        Def d = new Def("harbor", "Harbour at Night");
        Voxel w = d.w;
        int sea = 62, R = 260;
        d.water = 0x3F76E4; d.grass = 0x79C05A; d.foliage = 0x59AE30;
        for (int x = -R; x <= R; ++x) for (int z = -R; z <= R; ++z) {
            if (x * x + z * z > R * R) continue;
            int g = harborGround(x, z);
            boolean near = Math.abs(x) < 120 && Math.abs(z) < 120;
            for (int y = g - (near ? 2 : 0); y <= g; ++y) w.set(x, y, z, y < g ? "dirt" : "stone");
            if (g > sea) {
                w.set(x, g, z, g > sea + 1 ? "grass_block" : "sand");
                if (fbm(x / 6.0, z / 6.0, 2, 73) > .68) w.set(x, g, z, "stone");
                else if (g > sea + 1 && hash(x, g, z, 74) < .12) w.set(x, g + 1, z, "short_grass");
            } else {
                w.set(x, g, z, hash(x, g, z, 75) < .6 ? "gravel" : "sand");
                for (int y = g + 1; y <= sea; ++y) w.set(x, y, z, "water");
            }
        }
        // breakwater stones
        for (int z = -16; z <= 30; ++z) for (int x = 24; x <= 28; ++x) if (hash(x, 1, z, 76) < .7) w.set(x, sea + 1, z, hash(x, 2, z, 76) < .5 ? "cobblestone" : "andesite");
        // lighthouse (white with red bands), lantern room on top
        int lx = 26, lz = 34, base = sea + 1;
        w.cylinder(lx + .5, lz + .5, 6.5, sea - 4, base, "stone");
        for (int y = base + 1; y <= base + 24; ++y) {
            double rr = 3.6 - (y - base) * .04;
            w.cylinder(lx + .5, lz + .5, rr, y, y, ((y - base) / 4) % 2 == 0 ? "white_concrete" : "red_concrete");
            w.cylinder(lx + .5, lz + .5, rr - 1.2, y, y, "air");
        }
        int top = base + 25;
        w.cylinder(lx + .5, lz + .5, 4.2, top, top, "polished_blackstone");
        for (int y = top + 1; y <= top + 4; ++y) { w.cylinder(lx + .5, lz + .5, 3, y, y, "glass"); w.cylinder(lx + .5, lz + .5, 2, y, y, "air"); }
        w.cylinder(lx + .5, lz + .5, 1.2, top + 1, top + 3, "glowstone");
        w.cylinder(lx + .5, lz + .5, 3.4, top + 5, top + 5, "polished_blackstone");
        w.cylinder(lx + .5, lz + .5, 2.2, top + 6, top + 6, "polished_blackstone");
        w.set(lx, top + 7, lz, "lightning_rod");
        // pier from the shore to the south, lanterns on posts every 5 blocks
        for (int z = -20; z <= 26; ++z) {
            for (int x = -2; x <= 2; ++x) w.set(x, sea + 1, z, "spruce_planks");
            for (int x : new int[]{-2, 2}) w.set(x, sea + 2, z, "spruce_fence");
            if (Math.floorMod(z, 6) == 0) {
                for (int x : new int[]{-2, 2}) { for (int y = harborGround(x, z) + 1; y <= sea; ++y) w.set(x, y, z, "spruce_log"); w.set(x, sea + 3, z, "spruce_fence"); w.set(x, sea + 4, z, "lantern"); }
            }
        }
        for (int x = -6; x <= 6; ++x) for (int z = 27; z <= 32; ++z) w.set(x, sea + 1, z, "spruce_planks");
        w.set(0, sea + 2, 30, "campfire[lit=true,facing=north]");
        for (int x = -6; x <= 6; x += 12) { w.set(x, sea + 2, 32, "barrel[facing=up]"); w.set(x, sea + 3, 32, "lantern"); }
        // boathouse on stilts west of the pier
        for (int x = -16; x <= -6; x += 5) for (int z = 2; z <= 12; z += 5) for (int y = harborGround(x, z) + 1; y <= sea + 1; ++y) w.set(x, y, z, "stripped_spruce_log");
        house(w, -16, sea + 2, 2, 11, 11, 5, "spruce_planks", "spruce_stairs", true);
        // village on the hill
        int[][] houses = {{-30, -34, 9, 7}, {-14, -40, 8, 8}, {4, -36, 9, 7}, {20, -42, 8, 7}, {-40, -52, 9, 8}, {-6, -56, 10, 8}, {18, -60, 8, 8}, {36, -50, 9, 7}};
        String[][] styles = {{"spruce_planks", "spruce_stairs"}, {"stone_bricks", "dark_oak_stairs"}, {"oak_planks", "spruce_stairs"}, {"white_terracotta", "deepslate_tile_stairs"}};
        int hi = 0;
        for (int[] h : houses) {
            int gy = 0;
            for (int x = h[0]; x < h[0] + h[2]; ++x) for (int z = h[1]; z < h[1] + h[3]; ++z) gy = Math.max(gy, harborGround(x, z));
            String[] st = styles[hi++ % styles.length];
            w.fill(h[0], gy - 3, h[1], h[0] + h[2] - 1, gy, h[1] + h[3] - 1, "cobblestone");
            house(w, h[0], gy + 1, h[1], h[2], h[3], 5, st[0], st[1], true);
        }
        // a lantern-lit path from the pier up the hill
        for (int z = -21; z >= -60; --z) {
            int px = (int) Math.round(Math.sin(z / 9.0) * 5);
            int gy = harborGround(px, z);
            for (int x = px - 1; x <= px + 1; ++x) w.set(x, harborGround(x, z), z, "dirt_path");
            if (Math.floorMod(z, 7) == 0) { w.set(px + 2, gy + 1, z, "spruce_fence"); w.set(px + 2, gy + 2, z, "lantern"); }
        }
        // spruce trees on the hills
        for (int i = 0; i < 60; ++i) {
            int tx = (int) ((hash(i, 0, 2, 81) - .5) * 200), tz = -30 - (int) (hash(i, 1, 2, 81) * 80);
            if (Math.abs(tx) < 50 && tz > -66) continue;
            int gy = harborGround(tx, tz);
            if (gy <= sea + 1) continue;
            int hgt = 7 + (int) (hash(i, 2, 2, 81) * 6);
            for (int y = 1; y <= hgt; ++y) w.set(tx, gy + y, tz, "spruce_log");
            for (int y = 3; y <= hgt + 1; ++y) { double rr = Math.max(.6, (hgt + 1 - y) * .45); w.cylinder(tx + .5, tz + .5, rr, gy + y, gy + y, "spruce_leaves[persistent=true]"); w.set(tx, gy + y, tz, y <= hgt ? "spruce_log" : "spruce_leaves[persistent=true]"); }
        }

        // the moon low in the south-east, behind the lighthouse seen from the pier's west side
        double[] moonDir = {.55, .36, .75};
        d.toSun = new double[]{-moonDir[0], -moonDir[1], -moonDir[2]};
        d.daylight = 0; d.moon = 1; d.sky = new float[]{0, 0, 0};
        d.exposure = 6f;
        d.job.put("waterDispersion", "false");
        Track glide = new Track();     // low over the water past the boathouse towards the lighthouse and the moon path
        glide.moveLooking(0, 8, 1, new double[]{11, 63.6, -10}, new double[]{12, 64.4, 6}, new double[]{24, 68, 34}, new double[]{26, 74, 34}, 64, 62);
        d.shots.put("glide", glide);
        Track village = new Track();   // from the pier head, rising slowly, looking back at the lit village on the hill
        village.moveLooking(0, 8, 1, new double[]{8, 64.5, 30}, new double[]{6, 68, 22}, new double[]{-6, 68, -40}, new double[]{-4, 70, -46}, 62, 56);
        d.shots.put("village", village);
        return d;
    }

    // ------------------------------------------------------------------ 4. ice grotto
    /**
     * An ice cave: a winding tunnel of packed / blue ice through stone, clear ice crystals with froglights inside, a
     * frozen stream, opening into a cavern with a lava pool and a lava fall, a shaft of daylight through a hole in its roof.
     */
    static Def grotto() {
        Def d = new Def("grotto", "Ice Grotto");
        Voxel w = d.w;
        int zMin = -60, zMax = 44;
        w.fill(-40, 34, zMin - 4, 40, 86, zMax + 26, "stone");
        // tunnel: centre line wanders in x and y
        java.util.function.DoubleUnaryOperator cx = z -> 6 * Math.sin(z / 17.0), cy = z -> 52 + 2 * Math.sin(z / 23.0 + 1);
        for (int z = zMin; z <= zMax; ++z) {
            double c = cx.applyAsDouble(z), m = cy.applyAsDouble(z);
            double rw = 6.5 + 1.5 * noise(z / 8.0, 0, 91), rh = 5.5 + 1.2 * noise(z / 7.0, 3, 91);
            for (int x = (int) (c - rw - 2); x <= c + rw + 2; ++x) for (int y = (int) (m - rh - 2); y <= m + rh + 2; ++y) {
                double dx = (x + .5 - c) / rw, dy = (y + .5 - m) / rh;
                double wob = .12 * (fbm(x / 3.0 + z, y / 3.0, 2, 92) - .5);
                if (dx * dx + dy * dy <= 1 + wob && y > m - rh * .55) w.set(x, y, z, "air");
            }
        }
        // the cavern at the end
        int cz = zMax + 12;
        w.ellipsoid(0.5, 56, cz, 16, 11, 14, "air");
        w.fill(-20, 34, cz - 16, 20, 49, cz + 16, "stone");
        // walls: every stone block next to air becomes ice of some kind
        List<long[]> surface = new ArrayList<>();
        for (var e : new ArrayList<>(w.blocks.entrySet())) {
            long k = e.getKey(); int x = Voxel.kx(k), y = Voxel.ky(k), z = Voxel.kz(k);
            if (!e.getValue().equals("stone")) continue;
            boolean exposed = false;
            for (int[] n : new int[][]{{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}}) if (w.get(x + n[0], y + n[1], z + n[2]) == null) exposed = true;
            if (!exposed) continue;
            surface.add(new long[]{x, y, z});
            double t = fbm(x / 5.0 + y / 7.0, z / 5.0, 3, 93);
            boolean nearLava = z > cz - 8 && y < 52;
            String b = nearLava ? (t > .55 ? "basalt" : "blackstone") : t > .74 ? "blue_ice" : t > .64 ? "packed_ice" : t > .4 ? "snow_block" : t > .3 ? "calcite" : "stone";
            if (y >= 49 && w.get(x, y + 1, z) == null && !nearLava) b = t > .62 ? "packed_ice" : "snow_block";   // the floor (glossy ice everywhere sparkled under RR at video budgets)
            w.set(x, y, z, b);
        }
        // frozen stream along the tunnel floor: glossy blue ice (open water / clear ice there made the tunnel sparkle: caustics)
        for (int z = zMin; z <= zMax; ++z) {
            double c = cx.applyAsDouble(z), m = cy.applyAsDouble(z);
            int floorY = (int) Math.floor(m - 5.5 * .55) + 0;
            for (int x = (int) Math.round(c) - 1; x <= (int) Math.round(c) + 1; ++x) {
                int y = floorY; while (y > 40 && w.get(x, y, z) == null) --y;
                w.set(x, y, z, "blue_ice"); w.set(x, y - 1, z, "packed_ice");
            }
        }
        // blue-ice crystals from the walls (clear ice there: caustic sparkle at video budgets)
        String[] glow = {"pearlescent_froglight", "verdant_froglight", "ochre_froglight", "sea_lantern"};
        int crystals = 0;
        for (long[] p : surface) {
            int x = (int) p[0], y = (int) p[1], z = (int) p[2];
            if (z > zMax || hash(x, y, z, 95) > .006) continue;
            // grow away from the wall
            int[] dir = null;
            for (int[] n : new int[][]{{1, 0, 0}, {-1, 0, 0}, {0, -1, 0}, {0, 1, 0}}) if (w.get(x + n[0], y + n[1], z + n[2]) == null) { dir = n; break; }
            if (dir == null) continue;
            int len = 2 + (int) (hash(x, y, z, 96) * 4);
            for (int i = 1; i <= len; ++i) {
                int ax = x + dir[0] * i, ay = y + dir[1] * i, az = z + dir[2] * i;
                if (w.get(ax, ay, az) != null) break;
                w.set(ax, ay, az, "blue_ice");
                if (i <= len - 2 && dir[1] == 0) { w.set(ax, ay + 1, az, w.get(ax, ay + 1, az) == null ? "blue_ice" : w.get(ax, ay + 1, az)); }
            }
            ++crystals;
        }
        // lights set into the walls (froglights, a few sea lanterns), facing the tunnel directly
        int lights = 0;
        for (long[] p : surface) {
            int x = (int) p[0], y = (int) p[1], z = (int) p[2];
            if (z > zMax || y < 49 || hash(x, y, z, 99) > .035) continue;
            w.set(x, y, z, glow[lights++ % glow.length]);
        }
        // icicles from the ceiling
        for (long[] p : surface) {
            int x = (int) p[0], y = (int) p[1], z = (int) p[2];
            if (z > zMax || w.get(x, y - 1, z) != null || hash(x, y, z, 97) > .015) continue;
            int len = 1 + (int) (hash(x, y, z, 98) * 3);
            for (int i = 1; i <= len && w.get(x, y - i, z) == null; ++i) w.set(x, y - i, z, "packed_ice");
        }
        // cavern: lava pool, magma rim, a lava fall from a ledge, an opening in the roof
        for (int x = -9; x <= 9; ++x) for (int z = cz - 4; z <= cz + 10; ++z) {
            double e = (x / 9.0) * (x / 9.0) + ((z - cz - 3) / 7.0) * ((z - cz - 3) / 7.0);
            if (e > 1) continue;
            int y = 49; while (y > 40 && w.get(x, y, z) == null) --y;
            w.set(x, y, z, e > .75 ? "magma_block" : "lava");
            if (e <= .75) w.set(x, y - 1, z, "magma_block");
        }
        for (int y = 50; y <= 62; ++y) { w.set(0, y, cz + 11, "lava"); w.set(1, y, cz + 11, "lava"); }
        w.ellipsoid(4.5, 72, cz - 2, 3.2, 9, 3.2, "air");
        d.sunFrom(10, 74);
        d.exposure = 2.5f;
        d.frameSeconds = 64;          // interior lit indirectly: 1 s preview frames sparkled under RR, 4 s ones were clean
        d.job.put("dispersion", "false");
        d.job.put("fogDensity", "0.004"); d.job.put("fogHeight", "70"); d.job.put("fogFalloff", "4"); d.job.put("fogAnisotropy", "0.6");
        Track push = new Track();        // through the tunnel into the cavern
        push.path(0, 10, 1, u -> {
            double z = Track.lerp(zMin + 12, zMax + 2, u), z2 = z + 10;
            return Track.look(cx.applyAsDouble(z), cy.applyAsDouble(z) - .6, z, cx.applyAsDouble(z2), cy.applyAsDouble(z2) - 1.2, z2, 74);
        });
        d.shots.put("push", push);
        return d;
    }
    // ------------------------------------------------------------------ 5. cherry stream ("when light takes shape")
    /** centre line (x) of the stream at z */
    static double streamX(double z) { return 5 * Math.sin(z / 18.0) + 2 * Math.sin(z / 7.3 + 1); }
    static final int POOL_Z = -38;          // a pool ~5 blocks deep where the shot starts, a small scene on its floor
    static double streamHalf(double z) { return 5.5 + 1.8 * noise(z / 11.0, 0, 201); }

    /** top solid block of the cherry-stream ground at (x, z): a shallow bed (2-3 blocks of water) between grass banks */
    static int sakuraGround(int x, int z) {
        double c = streamX(z + .5), half = streamHalf(z + .5), d = Math.abs(x + .5 - c);
        double n = fbm(x / 14.0, z / 14.0, 3, 203);
        double px = (x + .5 - streamX(POOL_Z)) / 7.5, pz = (z + .5 - POOL_Z) / 8.5, pe = px * px + pz * pz;
        if (pe < 1) return (int) Math.floor(56.8 + 3.6 * pe * pe + .5 * (fbm(x / 4.0, z / 4.0, 2, 205) - .5));   // the pool
        if (pe < 2.6 && px > 0) return 62;   // a low shore on the sun side (+x): the sun reaches the pool floor
        if (d < half) {
            double t = d / half;
            return (int) Math.floor(59.4 + 2.2 * t * t + .9 * (fbm(x / 4.0, z / 4.0, 2, 205) - .5));
        }
        double bank = 62.4 + Math.min(4.5, (d - half) * .5) + 2.2 * (n - .5);
        double far = Math.max(0, Math.abs(x) - 60) * .12;          // rising sides close the valley
        return (int) Math.floor(Math.max(bank + far, 61.8));
    }

    /** a cherry tree leaning by (lx, lz) over its height: curved trunk, two branches, an open blossom canopy with a fringe */
    static void cherryTree(Voxel w, int bx, int gy, int bz, double lx, double lz, int seed) {
        int h = 5 + (int) (hash(bx, seed, bz, 211) * 3);
        double tx = bx, tz = bz;
        for (int y = 1; y <= h; ++y) {
            double u = (double) y / h, s = u * u;
            int x = (int) Math.round(bx + lx * s), z = (int) Math.round(bz + lz * s);
            w.set(x, gy + y, z, "cherry_log");
            if (y > 1) { int px = (int) Math.round(bx + lx * ((y - 1.0) / h) * ((y - 1.0) / h)), pz = (int) Math.round(bz + lz * ((y - 1.0) / h) * ((y - 1.0) / h));
                if (px != x && pz != z) w.set(px, gy + y, z, "cherry_log"); }
            tx = x; tz = z;
        }
        int top = gy + h;
        // two branches out of the upper trunk, away from each other
        double a = hash(bx, 1, bz, 212) * 2 * Math.PI;
        List<double[]> crowns = new ArrayList<>();
        crowns.add(new double[]{tx + .5, top + 1.5, tz + .5, 4.6, 2.3});
        for (int b = 0; b < 2; ++b) {
            double ang = a + b * Math.PI + (hash(bx, b, bz, 213) - .5);
            int len = 2 + (int) (hash(bx, b + 2, bz, 213) * 2);
            int x = (int) tx, z = (int) tz, y = top - 1;
            for (int i = 1; i <= len; ++i) {
                x = (int) Math.round(tx + Math.sin(ang) * i * 1.2); z = (int) Math.round(tz + Math.cos(ang) * i * 1.2); y = top - 1 + i / 2;
                w.set(x, y, z, Math.abs(Math.sin(ang)) > .7 ? "cherry_log[axis=x]" : "cherry_log[axis=z]");
            }
            crowns.add(new double[]{x + .5, y + 1.6, z + .5, 3.4, 1.9});
        }
        for (double[] c : crowns) {
            double r = c[3], ry = c[4];
            for (int x = (int) Math.floor(c[0] - r); x <= c[0] + r; ++x) for (int y = (int) Math.floor(c[1] - ry); y <= c[1] + ry; ++y)
                for (int z = (int) Math.floor(c[2] - r); z <= c[2] + r; ++z) {
                    double dx = (x + .5 - c[0]) / r, dy = (y + .5 - c[1]) / ry, dz = (z + .5 - c[2]) / r;
                    double e = dx * dx + dy * dy + dz * dz + .35 * (hash(x, y, z, 214) - .5);
                    if (e > 1 || w.get(x, y, z) != null) continue;
                    if (hash(x, y, z, 215) < .06) continue;             // a few holes (dappled light); the shafts come through the gaps between crowns
                    w.set(x, y, z, "cherry_leaves[persistent=true]");
                    // fringe hanging from the canopy's underside
                    if (dy < -.45 && hash(x, y, z, 216) < .22) {
                        int len = 1 + (int) (hash(x, y, z, 217) * 2);
                        for (int i = 1; i <= len && w.get(x, y - i, z) == null; ++i) w.set(x, y - i, z, "cherry_leaves[persistent=true]");
                    }
                }
        }
    }

    /**
     * "When light takes shape": a clear, shallow stream through a cherry grove in the late afternoon. The sun, low and in
     * front, comes through the gaps of the blossom canopies as shafts in a mist lying on the water (scattering), through
     * the water surface as moving caustics on the sand and pebbles of the bed (refraction), and through the petals
     * themselves (backlit leaves). The camera starts on the floor of a pool (a small scene lit by two lanterns in the
     * water), rises through the surface and glides upstream into the shafts.
     */
    static Def sakura() {
        Def d = new Def("sakura", "Cherry Stream");
        Voxel w = d.w;
        int sea = 62;
        d.water = 0x3FC4E0; d.grass = 0x7CBD55; d.foliage = 0x5DAE34;
        int x0 = -110, x1 = 110, z0 = -90, z1 = 170;
        for (int x = x0; x <= x1; ++x) for (int z = z0; z <= z1; ++z) {
            int g = sakuraGround(x, z);
            boolean near = Math.abs(x) < 50 && z < 90;
            for (int y = g - (near ? 3 : 1); y <= g; ++y) w.set(x, y, z, "dirt");
            double c = streamX(z + .5), half = streamHalf(z + .5), dd = Math.abs(x + .5 - c);
            if (g < sea) {      // the bed: sand with gravel and pebble patches, water above
                double t = fbm(x / 5.0, z / 5.0, 2, 221);
                w.set(x, g, z, t > .66 ? "gravel" : t < .3 ? "clay" : "sand");
                if (hash(x, g, z, 222) < .018) w.set(x, g, z, "mossy_cobblestone");
                for (int y = g + 1; y <= sea; ++y) w.set(x, y, z, "water");
                if (g < sea - 1 && hash(x, g, z, 223) < .05 && dd > 2) w.set(x, g + 1, z, "seagrass");
                if (dd > half - 1.6 && hash(x, sea, z, 224) < .05) w.set(x, sea + 1, z, "lily_pad");
            } else {
                boolean edge = dd < half + 1.4;
                w.set(x, g, z, edge ? (hash(x, g, z, 225) < .5 ? "moss_block" : "coarse_dirt") : "grass_block");
                double h = hash(x, g + 1, z, 226);
                if (!edge && h < .16) w.set(x, g + 1, z, "short_grass");
                else if (!edge && h < .19) w.set(x, g + 1, z, "fern");
            }
        }
        // rounded boulders along the banks and a few stepping stones through the water
        for (int i = 0; i < 40; ++i) {
            double z = z0 + 20 + hash(i, 0, 0, 231) * 200, side = hash(i, 1, 0, 231) < .5 ? -1 : 1;
            double x = streamX(z) + side * (streamHalf(z) + hash(i, 2, 0, 231) * 1.5 - .4);
            int g = sakuraGround((int) Math.floor(x), (int) Math.floor(z));
            double r = .9 + hash(i, 3, 0, 231) * 1.1;
            w.ellipsoid(x, Math.max(g, sea - 1) + .3, z, r, r * .7, r, hash(i, 4, 0, 231) < .5 ? "mossy_cobblestone" : "cobblestone");
        }
        for (int z : new int[]{24, 26, 28, 30}) {   // stepping stones across the stream upstream of the shot (seen at its end)
            double c = streamX(z);
            for (int k = -2; k <= 2; ++k) { int x = (int) Math.round(c + k * 2.2 + (z - 27) * .3); w.set(x, sea, z + (k & 1), "smooth_stone"); w.set(x, sea + 1, z + (k & 1), "smooth_stone_slab"); }
        }
        List<int[]> trees = new ArrayList<>();
        // the pool's floor: clean sand under a little scene, lit warm by two lanterns standing in the water
        int px = (int) Math.round(streamX(POOL_Z)), pz = POOL_Z;
        for (int x = px - 7; x <= px + 7; ++x) for (int z = pz - 8; z <= pz + 8; ++z) {
            int g = sakuraGround(x, z);
            if (g >= sea) continue;
            for (int y = g + 1; y <= sea; ++y) w.set(x, y, z, "water");
            w.set(x, g, z, hash(x, g, z, 251) < .1 ? "gravel" : "sand");
        }
        int fy = sakuraGround(px, pz) + 1;
        int lx = px - 2, lz = pz + 2;      // stone lantern (on the sunlit side of the pool) (mossy base, wall post, lantern, slab cap)
        w.set(lx, sakuraGround(lx, lz) + 1, lz, "mossy_stone_bricks");
        int ly = sakuraGround(lx, lz) + 2;
        w.set(lx, ly, lz, "mossy_stone_brick_wall[up=true,waterlogged=true]");
        w.set(lx, ly + 1, lz, "lantern[hanging=false,waterlogged=true]");
        w.set(lx, ly + 2, lz, "mossy_stone_brick_slab[type=bottom,waterlogged=true]");
        for (int x = px + 1; x <= px + 4; ++x) { int g = sakuraGround(x, pz + 4); w.set(x, g + 1, pz + 4, "stripped_cherry_log[axis=x]"); }   // a fallen trunk
        w.set(px + 2, sakuraGround(px + 2, pz + 4) + 2, pz + 4, "lantern[hanging=false,waterlogged=true]");
        w.set(px + 4, sakuraGround(px + 4, pz + 4) + 2, pz + 4, "sea_pickle[pickles=3,waterlogged=true]");
        String[] fans = {"brain_coral_fan", "brain_coral", "horn_coral_fan", "brain_coral_fan", "tube_coral"};   // brain coral is the pink one
        for (int i = 0; i < 16; ++i) {
            int x = px + (int) Math.round((hash(i, 0, 5, 252) - .5) * 9), z = pz + (int) Math.round((hash(i, 1, 5, 252) - .5) * 10);
            int g = sakuraGround(x, z);
            if (g >= sea - 1 || w.get(x, g + 1, z) != null && !w.get(x, g + 1, z).equals("water")) continue;
            w.set(x, g + 1, z, i % 4 == 3 ? "sea_pickle[pickles=" + (1 + i % 3) + ",waterlogged=true]" : fans[i % fans.length] + "[waterlogged=true]");
        }
        for (int i = 0; i < 30; ++i) {    // seagrass and pebbles around the scene
            int x = px + (int) Math.round((hash(i, 2, 5, 253) - .5) * 13), z = pz + (int) Math.round((hash(i, 3, 5, 253) - .5) * 15);
            int g = sakuraGround(x, z);
            if (g >= sea - 1 || !"water".equals(w.get(x, g + 1, z))) continue;
            w.set(x, g + 1, z, i % 3 == 0 ? "cobblestone_slab[type=bottom,waterlogged=true]" : "seagrass");
        }
        for (int i = 0; i < 9; ++i) {     // lily pads on the pool: dark leaves against the bright surface from below
            int x = px + (int) Math.round((hash(i, 4, 5, 254) - .5) * 12), z = pz + (int) Math.round((hash(i, 5, 5, 254) - .5) * 14);
            if ("water".equals(w.get(x, sea, z)) && w.get(x, sea + 1, z) == null) w.set(x, sea + 1, z, "lily_pad");
        }
        trees.add(new int[]{px - 12, pz - 9, 1});   // cherries beside the clearing, behind the camera: pink through the surface from below
        // the grove: an avenue of cherries leaning over both banks, more trees scattered over the valley
        for (int z = z0 + 6; z < 120; z += 8) for (int side = -1; side <= 1; side += 2) {
            if (z > POOL_Z - 8 && z < POOL_Z + 20) continue;     // a sunlit clearing around the pool (the low sun casts ~18-block shadows)
            double c = streamX(z), half = streamHalf(z);
            int x = (int) Math.round(c + side * (half + 2.5 + hash(z, side, 0, 241) * 4));
            int zz = z + (int) ((hash(z, side, 1, 241) - .5) * 4);
            trees.add(new int[]{x, zz, -side});
        }
        for (int i = 0; i < 140; ++i) {
            int x = (int) ((hash(i, 0, 2, 242) - .5) * 200), z = z0 + (int) (hash(i, 1, 2, 242) * 250);
            if (Math.abs(x - streamX(z)) < streamHalf(z) + 9) continue;
            if (Math.abs(x - streamX(POOL_Z)) < 24 && z > POOL_Z - 10 && z < POOL_Z + 24) continue;
            trees.add(new int[]{x, z, 0});
        }
        for (int[] t : trees) {
            int gy = sakuraGround(t[0], t[1]);
            if (gy < sea) continue;
            double lean = t[2] != 0 ? 2.2 + hash(t[0], 0, t[1], 243) * 1.5 : (hash(t[0], 1, t[1], 243) - .5) * 2;
            cherryTree(w, t[0], gy, t[1], t[2] != 0 ? t[2] * lean : lean, (hash(t[0], 2, t[1], 243) - .5) * 2, t[0] * 31 + t[1]);
            // fallen petals around the tree
            for (int x = t[0] - 5; x <= t[0] + 5; ++x) for (int z = t[1] - 5; z <= t[1] + 5; ++z) {
                int g = sakuraGround(x, z);
                if (g < sea || w.get(x, g + 1, z) != null && !w.get(x, g + 1, z).startsWith("short_grass") || hash(x, g, z, 244) > .45) continue;
                String[] f = {"north", "east", "south", "west"};
                w.set(x, g + 1, z, "pink_petals[facing=" + f[(int) (hash(x, 1, z, 245) * 4)] + ",flower_amount=" + (1 + (int) (hash(x, 2, z, 245) * 4)) + "]");
            }
        }

        d.sunFrom(-90, 32);           // afternoon, from the front left: shafts cross the stream; under water its glints through the
                                      // wavy surface stay out of the frame (sun ahead: the surface seen from below sparkled)
        d.exposure = .45f;
        d.frameSeconds = 32;
        d.job.put("waterDispersion", "false");
        d.job.put("waterTurbidity", "0.01");     // a little in-water scattering: the shafts continue under the surface (.02 speckled)
        d.job.put("strict", "false"); d.job.put("clampRadiance", "4");   // fireflies under water: sky light through the surface (refracted / totally reflected paths)
        // mist lying on the water, thinning above (shafts under the canopies; denser fog glared white looking into the sun)
        d.job.put("fogDensity", "0.012"); d.job.put("fogHeight", "64"); d.job.put("fogFalloff", "4"); d.job.put("fogAnisotropy", "0.45");
        Track stream = new Track();   // from the pool's floor up through the surface, then upstream into the shafts (10 s)
        double lanternX = lx + .5, lanternY = ly + 1.3, lanternZ = lz + .5;
        stream.path(0, 10, 1, u -> {
            double e = u * u * (3 - 2 * u), z = Track.lerp(POOL_Z - 1.5, -12, u * e), s = e;     // slow start at the little scene
            double y = Track.lerp(58.5, 66.2, s);     // 58.5: the surface (62.89) falls midway between two frames (5.29 s, 5.33 s)
            double b = Math.max(0, Math.min(1, (u - .12) / .5)), k = b * b * (3 - 2 * b);   // from the lantern to upstream
            double z2 = z + 16;
            return Track.look(streamX(z) + (1 - u) * 1.2, y, z,
                    Track.lerp(lanternX, streamX(z2), k), Track.lerp(lanternY - .8, Track.lerp(63.5, 66.8, u), k), Track.lerp(lanternZ, z2, k),
                    Track.lerp(64, 60, u));
        });
        d.shots.put("stream", stream);
        d.stillTimes.put("stream", new double[]{1.5, 6, 10});
        return d;
    }
}
