package dev.spectralgi;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;

/** A second shelf for full-resolution static block textures. Work in section space:
 * no extra indirection per ray, and no changes to model positions, tint or UV rotation.
 * A saved scene contains ordinary UVs and pixels and has no dependency on the pack.
 */
final class DetailLayout {
    record Sprite(String id,int x,int y,int proxy,int full) {}
    final int width, height, side, columns, rows, slots, unit, total;
    final List<Sprite> sprites;
    private final int[] grid;
    private final int perSquare;
    private final int[] spans;

    static boolean useProxies(int setting,long eligiblePixels) {
        if (eligiblePixels<=0 || setting==0) return false;
        return setting>0 || eligiblePixels>=(32L<<20);
    }

    DetailLayout(int w,int h,int maxRows,long bytes,List<Sprite> sources) {
        if (w<1024 || h<16 || ((w|h)&15)!=0 || w>32768 || h>32768 || (long)w*h>(1L<<28)
                || maxRows<0 || maxRows>32768-h || bytes<0)
            throw new IllegalArgumentException("Invalid detail atlas");
        width=w;
        height=h;
        sprites=List.copyOf(sources);
        side=sprites.stream().mapToInt(Sprite::full).max().orElse(1024);
        unit=sprites.stream().mapToInt(Sprite::full).min().orElse(side);
        if(side>1024 || unit<256) throw new IllegalArgumentException("Expected 256, 512 or 1024");
        columns=w/side;
        perSquare=(side/unit)*(side/unit);
        spans=new int[sprites.size()];
        int count=0;
        grid=new int[(w/16)*(h/16)];
        for(int i=0;i<sprites.size();i++) {
            var s=sprites.get(i);
            if (s.x<0 || s.y<0 || s.proxy<=0 || s.x>w-s.proxy || s.y>h-s.proxy ||
                    ((s.x|s.y|s.proxy)&15)!=0 || Integer.bitCount(s.full)!=1 || s.full<=s.proxy)
                throw new IllegalArgumentException("Invalid detail placement");
            spans[i]=(s.full/unit)*(s.full/unit);
            count+=spans[i];
            for(int y=s.y;y<s.y+s.proxy;y+=16) for(int x=s.x;x<s.x+s.proxy;x+=16) {
                int at=(y/16)*(w/16)+(x/16);
                if(grid[at]!=0) throw new IllegalArgumentException("Overlapping sprites");
                grid[at]=i+1;
            }
        }
        total=count;
        // Charge whole shelves, even the unused columns of the last one.
        int squares=(int)Math.min(Math.min(bytes/(12L*w*side),maxRows/side)*columns,
                                  (total+perSquare-1)/perSquare);
        slots=squares*perSquare;
        rows=usedRows(slots);
    }

    // Morton order within a square. An aligned run of 4 or 16 small
    // tiles is itself a square, suitable for one larger texture.
    private int offset(int bits) { return ((bits&1)+((bits>>1)&2))*unit; }
    int x(int slot) { return slot/perSquare%columns*side+offset(slot%perSquare); }
    int y(int slot) { return slot/perSquare/columns*side+offset((slot%perSquare)>>1); }
    int span(int id) { return spans[id]; }
    int usedRows(int count) { return (count+columns*perSquare-1)/(columns*perSquare)*side; }
    int capacity(int availableRows) { return Math.min(slots,Math.max(0,availableRows)/side*columns*perSquare); }

    /** Select in distance order, then pack largest first. No gaps within
     * the selected area, no live addresses stored in a photo or movie. */
    int plan(BitSet demand,float[] distances,int availableRows,int[] out) {
        int remaining=capacity(availableRows);
        var selected=new BitSet();
        var ids=demand.stream().boxed().sorted(Comparator.comparingDouble(i->distances[i])).iterator();
        while(remaining>0 && ids.hasNext()) {
            int id=ids.next();
            if(spans[id]>remaining) continue;
            selected.set(id);
            remaining-=spans[id];
        }
        int used=0;
        for(int size=perSquare;size>0;size/=4)
            for(int id=selected.nextSetBit(0);id>=0;id=selected.nextSetBit(id+1))
                if(spans[id]==size) { out[id]=used; used+=size; }
        return used;
    }
    int[] empty() {
        int[] result=new int[sprites.size()];
        Arrays.fill(result,-1);
        return result;
    }

    /** Mark the demand, redirect to committed slots, or both. Reject coordinates
     * that span sprite boundaries, including a neighbour exactly on the upper edge. */
    void map(ByteBuffer faces,int n,BitSet demand,int[] ready,int top) {
        map(faces,n,demand,ready,top,null);
    }

    void map(ByteBuffer faces,int n,BitSet demand,int[] ready,int top,DetailPriority proximity) {
        bind(faces,n,demand,ready,top,proximity,null);
    }

    int[] bind(ByteBuffer faces,int n,BitSet demand,int[] ready,int top,DetailPriority proximity,BitSet masked) {
        int[] cells=null;
        if(n<0 || n>faces.remaining()/100 || ready!=null && (ready.length!=sprites.size() || top<height))
            throw new IllegalArgumentException("Invalid detail mapping");
        for(int p=faces.position()+12,end=p+n*100;p<end;p+=100) {
            float cx=0,cy=0;
            for(int j=p;j<p+96;j+=24) {
                cx+=faces.getFloat(j);
                cy+=faces.getFloat(j+4);
            }
            if(!(cx>=0 && cy>=0 && cx<4 && cy<4)) continue;
            int index=grid[(int)(cy*(height/64f))*(width/16)+(int)(cx*(width/64f))]-1;
            if(index<0) continue;
            var s=sprites.get(index);
            boolean fits=true;
            for(int j=p;j<p+96;j+=24) {
                float x=faces.getFloat(j)*width-s.x, y=faces.getFloat(j+4)*height-s.y;
                if(!(x>=0 && x<=s.proxy && y>=0 && y<=s.proxy)) { fits=false; break; }
            }
            if(!fits) continue;
            if(proximity!=null) proximity.face(index,faces,p-12);
            if(demand!=null) demand.set(index);
            if(ready==null || ready[index]<0) continue;
            if(masked!=null && masked.get(index)) {
                int material=faces.getInt(p+84);
                if((material&255)==4 || (material&0x100ff)==0x10005)
                    cells=DetailMask.mark(cells,faces,p-12);
            }
            int slot=ready[index];
            if (slot>=slots || slot%spans[index]!=0) throw new IllegalArgumentException("Unknown detail slot");
            float scale=s.full/(float)s.proxy;
            int x=x(slot), y=y(slot)+top;
            for(int j=p;j<p+96;j+=24) {
                float dx=(faces.getFloat(j)*width-s.x)*scale;
                float dy=(faces.getFloat(j+4)*height-s.y)*scale;
                faces.putFloat(j,Math.min((x+dx)/width,Math.nextDown((float)(x+s.full)/width)));
                faces.putFloat(j+4,Math.min((y+dy)/height,Math.nextDown((float)(y+s.full)/height)));
            }
        }
        return cells;
    }
}
