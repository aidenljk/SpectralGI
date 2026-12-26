package dev.spectralgi;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/** Script parsing needs no game. Supply -Dffmpeg=<path> to run the
 * additional real codec checks without an OpenGL context. */
public final class FilmScriptTest {
    @FunctionalInterface private interface Operation { void run() throws IOException; }

    private static void check(boolean value,String hint) {
        if (!value) throw new AssertionError(hint);
    }

    private static void reject(Operation operation,String hint) throws IOException {
        try { operation.run(); }
        catch (IOException expected) { return; }
        throw new AssertionError(hint);
    }

    static void checkTerrain() {
        check(FilmScript.traced("none")==0 && FilmScript.traced("off")==0
                && FilmScript.traced("player")==1 && FilmScript.traced("all")==2
                && FilmScript.traced("boats")==3, "saved entity modes");
        var gate = new FilmScript.Settle();
        long sec = 1_000_000_000L;
        gate.reset(0);
        check(!gate.ready(sec,0,0,false,false),"empty scene");
        check(!gate.ready(2*sec,2,120,false,false),"new count");
        check(!gate.ready(3*sec,2,120,true,false),"off-screen work");
        check(!gate.ready(4*sec,2,120,true,false),"still working");
        check(gate.ready(4*sec+1,2,120,false,false),"edit starved stable camera");
        check(!gate.ready(5*sec,2,120,false,true),"bulk upload");
        check(!gate.ready(6*sec,2,120,false,false),"bulk needs settling");
        check(!gate.ready(7*sec,2,127,false,false),"count changed");
        check(gate.ready(9*sec,2,127,false,false),"resident");
        gate.reset(10*sec);
        check(!gate.ready(10*sec,0,127,false,false),"new take");
        check(gate.ready(11*sec,0,127,false,false),"zero settle");
        check(!gate.timedOut(130*sec-1) && gate.timedOut(130*sec),"timeout");
    }

    private static void checkArrival(Path file) throws IOException {
        Files.writeString(file,"""
                dimension the_nether
                player -16.5 70 -0.1 270 5
                run setblock -15 65 1 minecraft:lantern
                player ~ 67 ~
                dimension demo:glade
                ground 80 0
                loaded 119 -1
                run say ready
                """);
        var sequence=FilmScript.parse(file,24).setup;
        check(sequence.get(2).text().contains("minecraft:the_nether run tp"),"teleport dimension");
        var a=sequence.get(3).arrival();
        check(a.x()==-2 && a.z()==-1 && a.radius()==1,"negative destination");
        check(!a.ready("minecraft:overworld",(x,z)->true),"old dimension was accepted");
        check(!a.ready("minecraft:the_nether",(x,z)->x!=-1 || z!=0),"missing edge neighbour");
        check(a.ready("minecraft:the_nether",(x,z)->x>=-3 && x<=-1 && z>=-2 && z<=0),"resident destination");
        check(sequence.get(4).text().startsWith("setblock") && sequence.get(5).text().endsWith("~ 67 ~"),"setup order");
        check(sequence.get(6).text().startsWith("execute in demo:glade ") &&
                sequence.get(7).arrival().ready("demo:glade",(x,z)->x==5 && z==0),"modded ground");
        check(sequence.get(9).arrival().ready("demo:glade",(x,z)->x==7 && z==-1),"loaded column");
        for(String bad:new String[]{"loaded 1","loaded 1 2 3","loaded NaN 12","loaded ~ ~","player NaN 4 2",
                "at 1 find","at 1 find stone -1","at 1 find stone 4 4",
                "set modellimit", "set modellimit -1", "at 1 set modellimit 4097", "set modellimit 5 6", "set modellimit 1.5",
                "at 1 models 3", "set blockmodels", "at 0 set blockmodels maybe", "set traced both",
                "set traced all none", "at 0 set traced", "at 1 map 3 4","at 2 floor -1","at 1 caverns 1.5","at 1 entities NaN","at 1 entities -2",
                "set fogVolumes 1,2,3,4", "at 1 set fogVolumes 1,2,3,4,0,6,.1", "set fogVolumes off 1",
                "set heightFog .01,2,3","set heightFog off 1","at 0 set heightFog .01,2,3,NaN",
                "set bubbleVolumes 1,2,3,4", "at 1 set bubbleVolumes 1,2,3,4,0,6,.1",
                "set bubbles 1,5", "at 1 set bubbles NaN", "set bubbles off 1", "set bubbles 0,-1",
                "set snowCoating 1", "at 1 set snowCoating 1,39", "set snowCoating off 1",
                "set cloudIce NaN","set cloudIce 1.1","at 0 set cloudIce -1","set cloudIce off 1"}) {
            Files.writeString(file,bad);
            reject(()->FilmScript.parse(file,24),bad);
        }
    }

    static void checkHalls() {
        var halls = new FilmScout.Halls();
        halls.column(0, 0);
        halls.block(45, true);
        halls.column(0, 1);
        halls.block(1, true);  // no roof in this column
        halls.block(-1, true); // too low
        halls.block(-7, false);
        halls.block(-15, true); // non-solid roof
        halls.block(-57, true); // too high
        halls.column(0, 2);
        halls.block(90, true);
        halls.block(56, true);  // high floor
        check(halls.list().isEmpty(), "invalid cavern accepted");

        halls.column(-1, 0);
        halls.block(FilmScout.Halls.TOP, true);
        halls.block(55, true);
        halls.column(0, 0);
        halls.block(60, true);
        halls.block(54, true);
        halls.column(0, 0);
        halls.block(-1980, true);
        halls.block(-1994, true); // a different layer, even 2048 blocks below the floor
        check(halls.list().equals(" [-1,56,0 floor 2 headroom 22] [0,-1993,0 floor 1 headroom 13]"),
                "cavern scoring and headroom " + halls.list());
        for (int k = 1; k < 16; k++) {
            halls.column(40 * k, k);
            halls.block(40, true);
            halls.block(20, true);
        }
        String list = halls.list();
        check(list.chars().filter(v -> v == '[').count() == 10 && list.equals(halls.list()),
                "cavern limit and tie order");
    }

    static void checkBlockSearch() {
        var hits = new BlockSearch(-1, 150, -17, 5);
        check(hits.intersects(-16, 144, -32) && hits.intersects(0, 144, -16), "negative chunk edge");
        check(!hits.intersects(-16, 128, -32) && !hits.intersects(16, 144, -16), "distant section");
        hits.visit(-1, 145, -17);
        hits.visit(-4, 154, -17);
        hits.visit(-4, 154, -16);
        hits.visit(-1, 100, -17);
        check(hits.count() == 2 && hits.positions().equals(" -1,145,-17 -4,154,-17"), "inclusive radius and ties");
        for (int x = 4; x >= -6; --x)
            for (int z = -22; z < -11; z++) hits.visit(x, 150, z);
        check(hits.count() == 83, "total including discarded hits");
        String[] positions = hits.positions().trim().split(" ");
        check(positions.length == 16 && positions[0].equals("-1,150,-17") &&
                positions[15].equals("0,150,-19"), "nearest in stable order");
        var origin = new BlockSearch(0, -1, 0, 0);
        origin.visit(0, 0, 0);
        origin.visit(0, -1, 0);
        check(origin.count() == 1 && origin.positions().equals(" 0,-1,0"), "zero radius");
    }

    private static void checkParser(Path dir) throws IOException {
        checkTerrain();
        checkBlockSearch();
        checkHalls();
        check(FilmScript.cloudIce("off")==-1 && FilmScript.cloudIce(".5")==.5f,"cloud preset");
        Path file=dir.resolve("test.shot");
        checkArrival(file);
        Files.writeString(file,"\ufeff#intro\n"+"""
                frames 2
                fps 24
                speed .5
                run say    hello # trailing comment
                run execute if block ~ ~ ~ #minecraft:logs run say yes
                weather rain
                at 1 cmd say "quoted # still here"
                at .25 snapshot wave 10
                at 0 snapshot first
                at -0.25 snapshot preview 4
                at 1 stop
                cam 2 pos h 0 1 2 ease
                cam 0 pos w 2 3 4 look p 1 2 3 fov 50
                """);
        var shot=FilmScript.parse(file,24);
        check(shot.name.equals("test") && shot.frames==2 && shot.video && !shot.png && shot.speed==.5,"defaults");
        check(shot.setup.get(1).text().equals("weather rain"),"weather");
        check(shot.setup.get(2).text().equals("say    hello"),"command whitespace");
        check(shot.setup.get(3).text().contains("#minecraft:logs"),"block tag");
        check(shot.actions.get(1).verb().equals("stop") && shot.actions.get(0).rest().equals("say \"quoted # still here\""),"stable times");
        check(shot.snapshots.get(0).name().equals("preview") && shot.snapshots.get(0).due(-.25,false), "preroll still");
        check(shot.snapshots.get(1).radius()==12 && !shot.snapshots.get(1).due(0,false) &&
                shot.snapshots.get(1).due(0,true), "zero preroll");
        var wave=shot.snapshots.get(2);
        check(wave.radius()==10 && !wave.due(5./24,true) && wave.due(6./24,true), "snapshot at frame six");
        check(shot.keys.get(0).look().kind()=='p' && shot.keys.get(1).ease(),"camera track");
        reject(()->FilmScript.parse(file,60),"clock mismatch");
        Files.writeString(file,"set reference on\nat .1 set reference off\n");
        var reference = FilmScript.parse(file,24);
        check(reference.setup.getLast().text().equals("reference on") &&
                reference.actions.getFirst().rest().equals("reference off"),"reference switch");
        Files.writeString(file,"set spectrum full\nat .1 set spectrum balanced\n");
        var spectral=FilmScript.parse(file,24);
        check(spectral.actions.get(0).rest().equals("spectrum balanced") && LiveTransport.parse("full")==LiveTransport.FULL &&
                LiveTransport.parse("rgb")==LiveTransport.RGB && LiveTransport.parse("balanced")==LiveTransport.BALANCED &&
                LiveTransport.parse("fast")==LiveTransport.FAST,"transport");
        for (String invalid:new String[]{"name ../a","name ..","name folder\\a","name C:take","out foo","frames 0",
                "set reference","at .2 set reference maybe","set reference on off",
                "set spectrum","at 1 set spectrum bad","set spectrum fast extra",
                "every 0","wait -1","preroll NaN","settle Infinity","at NaN stop","at 1 snapshot ../outside",
                "at 0 snapshot","at .1 snapshot sea -1","at 0 snapshot name 12 extra","cam 1 pos w 0 NaN 2","cam 0 look w 1 2 3"}) {
            Files.writeString(file,invalid);
            reject(()->FilmScript.parse(file,24),invalid);
        }
        Files.writeString(file,"out none\n");
        var measure=FilmScript.parse(file,24);
        check(!measure.png && !measure.video,"timing only");
    }

    private static void checkEncoder(Path dir) throws IOException {
        Path out=dir.resolve("take.mkv");
        Files.writeString(out,"previous");
        reject(()->{
            try (var encoder=new FilmEncoder(dir.resolve("missing-program").toString(),out,4,4,24,1)) {
                encoder.finish();
            }
        },"missing encoder");
        String binary=System.getProperty("ffmpeg");
        if (binary!=null) {
            try (var encoder=new FilmEncoder(binary,out,64,32,24,2)) {
                encoder.checkFrame(64,32);
                reject(()->encoder.checkFrame(32,64),"same bytes, other shape");
                reject(()->encoder.write(ByteBuffer.allocate(12)),"short frame");
                encoder.write(ByteBuffer.allocate(encoder.frameBytes()));
                reject(encoder::finish,"short take");
            }
            check(Files.readString(out).equals("previous"),"damaged earlier take");
            try (var encoder=new FilmEncoder(binary,out,64,32,24,4)) {
                ByteBuffer pixels=ByteBuffer.allocateDirect(encoder.frameBytes());
                for (int i=0;i<4;++i) {
                    pixels.clear();
                    for (int y=0;y<32;y++) for(int x=0;x<64;x++)
                        pixels.putInt(y<16?0xff0000ff:0x0000ffff);
                    encoder.write(pixels.flip());
                }
                reject(()->encoder.write(pixels.rewind()),"extra frame");
                encoder.finish();
            }
            check(Files.size(out)>100,"no output");
        } else check(Files.readString(out).equals("previous"),"missing program damaged take");
        try (var files=Files.list(dir)) {
            check(files.noneMatch(path->path.getFileName().toString().startsWith(".recording-")),"orphaned recording");
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir=Files.createTempDirectory(Path.of("."),"takes-");
        checkParser(dir);
        checkEncoder(dir);
        if(args.length>0) {
            try(var paths=Files.list(Path.of(args[0]))) {
                var shots=paths.filter(path->path.toString().endsWith(".shot")).sorted().toList();
                check(!shots.isEmpty(),"no sample scripts");
                for (Path file:shots) FilmScript.parse(file,24);
                System.out.println("Checked "+shots.size()+" scripts");
            }
        }
        System.out.println("PASS film scripts, capture failures and publication in "+dir);
    }
}
