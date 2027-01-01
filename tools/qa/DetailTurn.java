package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.Arrays;
import java.util.zip.ZipFile;

/**
 * Check the 48 MiB Copperleaf-3001024 turn in shots/shots-detail-turn.txt.
 * Run with capturesDir pack.zip [--observe] [--live=game.log].
 * Requires all 54 inward faces of
 * each viewed wall to address the original three-plane tiles after settling.
 */
public final class DetailTurn {
    private static final int SIDE=1024;
    private static final String[] BLOCKS={"copper_block","oxidized_copper","iron_block","gold_block",
                                         "polished_deepslate","bricks","quartz_block_side","stone"};
    private static final String[] SHOTS={"south","west","north","east","steady","return"};
    private static final int[] LOOK={0,1,2,3,3,0};

    private static float average(ByteBuffer q,int i) {
        return .25f*(q.getFloat(i)+q.getFloat(i+24)+q.getFloat(i+48)+q.getFloat(i+72));
    }

    // Inward face centroids only. Exclude caps, backs and the tiled floor.
    private static int material(float x,float y,float z) {
        if(y<152.4f || y>157.6f) return -1;
        if(x>950 && x<959) {
            if(Math.abs(z-850)<.001f) return x<954?0:1;
            if(Math.abs(z-835)<.001f) return x<954?4:5;
        }
        if(z>838 && z<847) {
            if(Math.abs(x-947)<.001f) return z<842?2:3;
            if(Math.abs(x-962)<.001f) return z<842?6:7;
        }
        return -1;
    }

    private static boolean audit(Path file,ZipFile zip,int wall) throws Exception {
        var s=SceneSnapshot.load(file);
        int top=s.atlasH-SIDE;
        if(s.atlasW!=4*SIDE || top<s.atlasUvRows || s.normal==null || s.spec==null)
            throw new AssertionError("Expected one detail row and all maps");
        var slots=new int[8];
        Arrays.fill(slots,-2);
        var uses=new int[8];
        for(var section:s.sections) {
            int x=section.x()*16,y=section.y()*16,z=section.z()*16;
            if(x>962 || x+16<947 || z>850 || z+16<835 || y>157 || y+16<152) continue;
            var q=section.quads();
            for(int p=0;p<section.count()*100;p+=100) {
                int i=material(x+average(q,p),y+average(q,p+4),z+average(q,p+8));
                if(i<0) continue;
                float u=average(q,p+12)*s.atlasW,v=average(q,p+16)*s.atlasUvRows;
                int slot=v<top?-1:(int)(u/SIDE);
                if(slot>=4 || (slots[i]!=-2 && slots[i]!=slot)) throw new AssertionError("Mixed tile for "+BLOCKS[i]);
                if(slot>=0) {
                    for(int j=p+12;j<p+96;j+=24) {
                        float a=q.getFloat(j)*s.atlasW-slot*SIDE,b=q.getFloat(j+4)*s.atlasUvRows-top;
                        if(!(a>=0 && a<=SIDE && b>=0 && b<=SIDE)) throw new AssertionError("Bad footprint");
                    }
                }
                slots[i]=slot;
                uses[i]++;
            }
        }
        int visible=0,checked=0;
        for(int i=0;i<8;i++) {
            if(uses[i]!=(i%2==0?24:30)) throw new AssertionError("Incomplete walls "+Arrays.toString(uses));
            if(slots[i]<0) continue;
            int left=slots[i]*SIDE;
            String id="minecraft:block/"+BLOCKS[i];
            if(CheckDetail.compare(s.atlas,s.atlasW,left,top,zip,id,"")!=SIDE ||
               CheckDetail.compare(s.spec,s.atlasW,left,top,zip,id,"_s")!=SIDE ||
               CheckDetail.compare(s.normal,s.atlasW,left,top,zip,id,"_n")!=SIDE)
                throw new AssertionError("Not a 1024 sprite "+id);
            checked++;
            if(i/2==wall) visible+=uses[i];
        }
        System.out.printf("%s %d/54 facing at full resolution, %d RGBA texels verified, slots %s%n",
                file.getFileName(),visible,checked*3*SIDE*SIDE,Arrays.toString(slots));
        return visible==54;
    }

    // The live publisher and the still freezer select tiles independently.
    // This fixed fixture retains every wall after arrival, so slot logs can
    // diagnose the live policy without using any of the saved scene bytes.
    private static void live(Path file,boolean observe) throws Exception {
        var publish=Pattern.compile("Block detail: (\\S+) in slot (\\d+), (\\d+) active");
        var stats=Pattern.compile("PROMO: stats (\\S+) ");
        String[] slots=new String[4];
        int updates=0,seen=0,pass=0,active=0;
        try(var lines=Files.newBufferedReader(file)) {
            for(String line;(line=lines.readLine())!=null;) {
                var tile=publish.matcher(line);
                if(tile.find()) {
                    slots[Integer.parseInt(tile.group(2))]=tile.group(1);
                    active=Integer.parseInt(tile.group(3));
                    updates++;
                }
                var shot=stats.matcher(line);
                if(!shot.find()) continue;
                if(shot.group(1).equals("arrival")) {
                    updates=0;
                    continue;
                }
                if(seen>=SHOTS.length || !SHOTS[seen].equals(shot.group(1)))
                    throw new AssertionError("Unexpected shot "+shot.group(1));
                int k=LOOK[seen]*2;
                var names=Arrays.asList(slots);
                boolean covered=names.contains("minecraft:block/"+BLOCKS[k]) &&
                        names.contains("minecraft:block/"+BLOCKS[k+1]);
                if(covered && active==slots.length) pass++;
                System.out.printf("Live %s %s, %d publications %s%n",SHOTS[seen],
                        covered?"both":"partial",updates,names);
                if(SHOTS[seen].equals("steady") && updates!=0 && !observe)
                    throw new AssertionError("Unnecessary publication after small turn");
                updates=0;
                seen++;
            }
        }
        System.out.printf("%d/%d complete live views%n",pass,SHOTS.length);
        if(seen!=SHOTS.length || (!observe && pass!=seen)) throw new AssertionError("Live detail missing");
    }

    public static void main(String[] args) throws Exception {
        if(args.length<2) throw new IllegalArgumentException("capturesDir pack.zip [--observe] [--live=game.log]");
        boolean observe=false;
        Path log=null;
        for(int i=2;i<args.length;i++) {
            if(args[i].equals("--observe")) observe=true;
            else if(args[i].startsWith("--live=")) log=Path.of(args[i].substring(7));
            else throw new IllegalArgumentException("Unexpected argument "+args[i]);
        }
        int pass=0;
        try(var zip=new ZipFile(args[1])) {
            for(int i=0;i<SHOTS.length;i++)
                if(audit(Path.of(args[0],SHOTS[i]+".sgscene"),zip,LOOK[i])) ++pass;
        }
        System.out.printf("%d/%d complete views%n",pass,SHOTS.length);
        if(log!=null) live(log,observe);
        if(!observe && pass!=SHOTS.length) throw new AssertionError("Visible details lost");
    }
}
