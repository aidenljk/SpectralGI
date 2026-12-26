import dev.spectralgi.SceneSnapshot;
import java.nio.*;
import java.nio.file.Path;
import java.util.*;

/** Load a captured Overworld surface from a camera well above the detailed
 * section range. All the columns in this QA lake have terrain below them. */
public final class HorizonCaptureTest {
    static final int SIDE=16;
    static long key(int x,int z) { return ((long)x<<32) ^ (z&0xffffffffL); }
    static void check(boolean cond,String what) {if(!cond)throw new AssertionError(what);}
    static void inspect(String name) throws Exception {
        SceneSnapshot s=SceneSnapshot.load(Path.of(name));
        Map<Long,SceneSnapshot.Section> tiles=new HashMap<>();
        int faces=0,water=0,miss=0,open=0,examples=0;
        int occupied=0;
        for(var tile:s.sections) {
            if(tile.y()!=SceneSnapshot.HORIZON_KEY_Y) continue;
            check(tiles.put(key(tile.x(),tile.z()),tile)==null,"duplicate tile");
            int[][] above=new int[SIDE][SIDE],below=new int[SIDE][SIDE];
            ByteBuffer buf=tile.quads().duplicate().order(ByteOrder.nativeOrder());
            for(int i=0;i<tile.count();++i) {
                int at=i*100, material=buf.getInt(at+96);
                check((material&255)==8,"proxy material");
                if((material&256)!=0) ++water;
                ++faces;
                float x0=buf.getFloat(at),y0=buf.getFloat(at+4),z0=buf.getFloat(at+8);
                float x1=buf.getFloat(at+48),y1=buf.getFloat(at+52),z1=buf.getFloat(at+56);
                check(x0>=0 && z0>=0 && x1<=16 && z1<=16 && y1>=y0,"tile bounds");
                if(y0!=y1)continue;
                boolean up=buf.getFloat(at+32)>z0;
                for(int x=(int)x0;x<x1;++x)for(int z=(int)z0;z<z1;++z) {
                    if(up)above[x][z]++;else below[x][z]++;
                }
            }
            for(int x=0;x<SIDE;x++)for(int z=0;z<SIDE;z++) {
                if(above[x][z]>0)occupied++;
                else {
                    miss++;
                    if(examples++<4)System.out.printf("missing x=%d z=%d%n",tile.x()*16+x,tile.z()*16+z);
                }
                if(below[x][z]>0 && above[x][z]<2)open++;
            }
        }
        System.out.printf("tiles %d faces %d water %d top holes %d orphan ceilings %d occupied %d%n",
                tiles.size(),faces,water,miss,open,occupied);
        check(tiles.size()>100 && faces>=tiles.size() && water>0,"captureHorizon high view required");
        check(miss==0 && open==0,"uncovered columns");
    }
    public static void main(String[] args) throws Exception {
        check(args.length>0,"Pass the high or down .sgscene file from the QA lake");
        for (String file:args)inspect(file);
        System.out.println("PASS horizon capture");
    }
}
