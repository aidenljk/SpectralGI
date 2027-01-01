package dev.spectralgi;

import java.nio.*;
import java.util.*;

/** Slot lifetime, capture independence and sub-rect UVs, no game required. */
public final class DetailLayoutTest {
    static final int W=2048,H=1024;
    static final List<DetailLayout.Sprite> sprites=List.of(
            new DetailLayout.Sprite("fern:block/fan",0,0,128,1024),
            new DetailLayout.Sprite("block:glass",128,0,128,512),
            new DetailLayout.Sprite("block:lamp",1920,896,128,1024));
    static void require(boolean value) { if(!value) throw new AssertionError(); }
    static BitSet bits(int... indices) {
        BitSet result=new BitSet();
        for(int index:indices) result.set(index);
        return result;
    }
    static void quad(ByteBuffer b,int x,int y,int r) {
        // Deliberately rotated and mirrored. Distinct values everywhere else.
        for(int k=0;k<4;k++) b.putFloat(k+1).putFloat(1).putFloat(2)
            .putFloat((x+(k==1||k==2?0:r))/(float)W)
            .putFloat((y+(k>=2?0:r))/(float)H).putInt(-19);
        b.putInt(0x704);
    }
    static boolean stamped(int[] words,int x,int y,int z) {
        int n=x+16*y+256*z;
        return words!=null && (words[n>>5] & (1<<(n&31)))!=0;
    }
    static void depth(DetailLayout layout) {
        var b=ByteBuffer.allocate(128).order(ByteOrder.nativeOrder());
        b.position(12);
        quad(b,0,0,128);
        b.flip().position(12);
        int[] slots=layout.empty();
        var active=bits(0);
        require(layout.bind(b,1,null,slots,H,null,active)==null);
        slots[0]=0;
        var plain=ByteBuffer.allocate(128).order(ByteOrder.nativeOrder());
        plain.put(b.duplicate()).flip();
        plain.putInt(96,0x200);
        require(layout.bind(plain,1,null,slots,H,null,active)==null);
        var words=layout.bind(b,1,null,slots,H,null,active);
        // x runs from 1 to 4, y and z collapse to section grid planes.
        int count=0;
        for(int x=0;x<16;x++) for(int y=0;y<16;y++) for(int z=0;z<16;z++) {
            boolean hit=x>=1 && x<4 && y<2 && z>=1 && z<=2;
            require(stamped(words,x,y,z)==hit);
            if(hit) count++;
        }
        require(count==12);
        // Last bit in a word, translated outside the section, and an invalid vertex.
        for(int i=0;i<96;i+=24)
            b.putFloat(i+12,15.5f).putFloat(i+16,15.5f).putFloat(i+20,16);
        require(stamped(DetailMask.mark(null,b,12),15,15,15));
        for(int i=0;i<96;i+=24) b.putFloat(i+20,16.001f);
        require(DetailMask.mark(null,b,12)==null);
        b.putFloat(20,Float.NaN);
        require(DetailMask.mark(null,b,12)==null);
    }
    static void mapping(DetailLayout d) {
        ByteBuffer b=ByteBuffer.allocateDirect(512).order(ByteOrder.nativeOrder());
        b.position(12);
        quad(b,0,0,128);       // full bounds, including a neighbouring sprite
        quad(b,151,17,48);     // portion of a smaller 512 map
        quad(b,117,0,18);      // overlaps the grid boundary
        quad(b,1920,896,128);  // last pixel
        quad(b,0,1024,128);    // entity shelf
        b.flip().position(12);
        ByteBuffer copy=ByteBuffer.allocate(b.capacity()).order(b.order());
        copy.position(12).put(b.duplicate()).flip().position(12);
        BitSet demand=new BitSet();
        d.map(b,5,demand,null,0);
        require(demand.equals(bits(0,1,2)) && b.equals(copy));
        var ready=d.empty();ready[0]=4;ready[1]=0;
        d.map(b,5,null,ready,H+512);
        require(b.position()==12 && b.remaining()==500);
        for(int i=12;i<512;i+=4) {
            int field=(i-12)%100;
            if(i>=212 || field<12 || field>88 || (field%24!=12 && field%24!=16))
                require(b.getInt(i)==copy.getInt(i));
        }
        require(b.getFloat(24)==Math.nextDown(1f));
        require(b.getFloat(28)==Math.nextDown(2.5f));
        require(b.getFloat(48)==.5f && b.getFloat(76)==1.5f);
        require(b.getFloat(124)*W==(23+48)*4 && b.getFloat(128)*H==H+512+(17+48)*4);
        // The same bytes can target an entirely separate photo layout.
        d.map(copy,5,null,new int[]{-1,-1,0},H+12);
        require(copy.getFloat(24)==.0625f && copy.getFloat(376)*H==H+12);
        require(b.getFloat(376)*H==896);
    }
    static void lifetime(DetailLayout d) {
        DetailCache cache=new DetailCache(d);
        var pending=new HashSet<Long>();
        cache.track(2,bits(2));
        cache.track(3,bits(0,2));
        cache.track(4,bits(1,2));
        require(cache.next()==2);
        cache.commit(2,cache.slot(2),pending);
        require(pending.equals(Set.of(2L,3L,4L)) && cache.ready[2]==0);
        pending.clear();
        cache.commit(0,cache.slot(0),pending);
        require(pending.equals(Set.of(3L)) && cache.next()==-1 && cache.waiting()==1);
        cache.remove(2);
        cache.track(3,bits(0));
        require(cache.next()==-1 && cache.slot(1)<0);
        cache.track(4,bits(1));
        require(cache.next()==1 && cache.slot(1)==0);
        cache.track(5,bits(2));
        require(cache.slot(1)<0); // reference returned while loading
        cache.remove(5);
        cache.begin(1,0);
        require(cache.ready[2]<0 && cache.ready[1]<0);
        // After the first strip the old slot must never come back, even
        // if the new request is cancelled and another section returns.
        cache.track(5,bits(2));
        require(cache.ready[2]<0 && cache.slot(1)==0);
        cache.remove(4);
        require(cache.slot(1)<0 && cache.ready[2]<0 && cache.slot(2)==0);
        cache.track(4,bits(1));
        cache.remove(5);
        cache.commit(1,0,pending);
        require(cache.ready[2]<0 && cache.ready[1]==0 && cache.ready[0]==4);
        cache.track(3,bits(2));
        require(cache.next()==2);
        cache.reset();
        require(cache.active()==0 && cache.slot(2)<0);
        cache.track(7,bits(1,2));
        require(cache.active()==1 && cache.next()==2);
        cache.reject(2);
        cache.track(7,bits(2));
        require(cache.next()<0 && cache.active()==0);
    }
    static void priority(DetailLayout d) {
        var near=new DetailPriority(3);
        var b=ByteBuffer.allocate(100).order(ByteOrder.nativeOrder());
        quad(b,0,0,128);
        near.face(0,b,0);
        near.put(1,0,0,0,bits(0));
        near.face(1,b,0);
        near.put(2,-1,0,0,bits(1));
        near.face(2,b,0);
        near.put(3,10,0,0,bits(2));
        var cache=new DetailCache(d);
        var pending=new HashSet<Long>();
        cache.track(3,bits(2));cache.track(1,bits(0));cache.track(2,bits(1));cache.track(4,bits(1));
        float[] a=near.distances(0,1,1);
        var frozen=d.empty();
        require(d.plan(bits(0,1,2),a,1024,frozen)==5);
        require(Arrays.equals(frozen,new int[]{0,4,-1}));
        require(cache.choose(a,pending)==0);
        cache.commit(0,cache.slot(0),pending);
        require(cache.choose(a,pending)==1);
        cache.commit(1,cache.slot(1),pending);
        pending.clear();
        require(cache.choose(a,pending)<0 && pending.isEmpty());
        a=near.distances(160,1,1);
        require(cache.choose(a,pending)<0 && pending.equals(Set.of(2L,4L)));
        // One user is evicted, one rebinds. There must be no interval in
        // which a deferred section can see the replacement's texels.
        require(cache.slot(2)<0 && cache.busy() && cache.ready[1]<0);
        cache.remove(4);
        require(cache.slot(2)<0 && cache.busy());
        cache.track(2,bits(1));
        require(!cache.busy() && cache.choose(a,pending)==2 && cache.slot(2)==4);
        cache.commit(2,cache.slot(2),pending);
        require(cache.ready[2]==4 && cache.ready[0]==0 && cache.ready[1]<0);
        require(cache.choose(a,pending)<0 && !cache.busy());
        cache.choose(near.distances(0,0,0),pending);
        require(cache.busy());
        cache.reset();
        cache.track(12,bits(0,2));
        require(!cache.busy() && cache.slot(2)==4);
    }
    static void facing(DetailLayout d) {
        DetailView east=DetailView.of(1,0,0,0,1,0,1,.5f);
        DetailView west=DetailView.of(-1,0,0,0,1,0,1,.5f);
        require(east!=null && west!=null && !east.near(west));
        require(east.near(DetailView.of(1,0,.01f,0,1,0,1,.51f)));
        require(!east.near(DetailView.of(1,0,0,0,0,1,1,.5f)));
        require(!east.near(DetailView.of(1,0,0,0,1,0,.3f,.15f)));
        require(DetailView.from(new float[14])==null);
        require(DetailView.of(1,0,0,1,0,0,1,.5f)==null);
        require(DetailView.of(1,0,0,0,1,0,Float.NaN,.5f)==null);
        float[] camera=new float[14];
        camera[3]=camera[10]=1; camera[12]=.5f; camera[13]=2;
        var lens=DetailView.from(camera);
        require(east.near(lens));
        require(lens.score(225,10,5,10)==225 && lens.score(200,10,10,0)>200);
        require(lens.score(200,10,0,10)==200);
        require(lens.score(4,-2,0,0)<36 && lens.score(256,-16,0,0)>512);

        var index=new DetailPriority(3);
        var b=ByteBuffer.allocate(100).order(ByteOrder.nativeOrder());
        quad(b,0,0,128);
        for(int id=0;id<3;++id) {
            index.face(id,b,0);
            index.put(id,id-1,0,0,bits(id));
        }
        // From the same camera position, either heading sees one
        // remote wall. The small sprite at the eye remains resident.
        int[] forward=d.empty(),backward=d.empty();
        float[] a=index.distances(2,2,2,east);
        require(a[1]==0 && a[0]>a[2] && a[2]==256);
        d.plan(bits(0,1,2),a,1024,forward);
        require(forward[1]>=0 && forward[2]>=0 && forward[0]<0);
        a=index.distances(2,2,2,west);
        require(a[1]==0 && a[0]==256 && a[2]>a[0]);
        d.plan(bits(0,1,2),a,1024,backward);
        require(backward[1]>=0 && backward[0]>=0 && backward[2]<0);
        a=index.distances(2,2,2);
        require(a[0]==a[2]);
    }

    static void mixed() {
        var table=new ArrayList<DetailLayout.Sprite>();
        for(int i=0;i<9;i++) table.add(new DetailLayout.Sprite("mixed"+i,i*128,0,128,
                    i==0 || i==8?1024:i<4?512:256));
        var d=new DetailLayout(W,H,1024,24L<<20,table);
        var all=bits(0,1,2,3,4,5,6,7,8);
        var distances=new float[]{0,20,30,40,50,60,70,80,1000};
        int[] frozen=d.empty();
        require(d.slots==32 && d.total==48 && d.unit==256 && d.plan(all,distances,1024,frozen)==32);
        require(Arrays.equals(frozen,new int[]{0,16,20,24,28,29,30,31,-1}));
        BitSet cells=new BitSet();
        for(int id=0;id<8;id++) {
            int slot=frozen[id],n=table.get(id).full(),x=d.x(slot),y=d.y(slot);
            require(x%n==0 && y%n==0 && x+n<=W && y+n<=1024);
            for(int j=y;j<y+n;j+=256) for(int i=x;i<x+n;i+=256) {
                int bit=(j/256)*(W/256)+i/256;
                require(!cells.get(bit));
                cells.set(bit);
            }
        }
        require(cells.cardinality()==32);
        var c=new DetailCache(d);
        var pending=new HashSet<Long>();
        for(int i=0;i<9;i++) c.track(i,bits(i));
        for(int i=0;i<8;i++) {
            require(c.choose(distances,pending)==i && c.slot(i)==frozen[i]);
            c.commit(i,c.slot(i),pending);
        }
        require(c.next()<0 && !c.busy() && c.waiting()==1);
        distances[8]=1;
        distances[1]=100;
        // The nearest of the seven small textures protects the entire square.
        distances[2]=2;
        pending.clear();
        require(c.choose(distances,pending)<0 && !c.busy() && pending.isEmpty());
        distances[2]=105;
        require(c.choose(distances,pending)<0 && c.busy() && pending.size()==7);
        for(int i=1;i<8;i++) {
            require(pending.contains((long)i) && c.ready[i]<0 && c.slot(8)<0);
            c.track(i,bits(i));
        }
        require(!c.busy() && c.choose(distances,pending)==8 && c.slot(8)==16);
        c.commit(8,16,pending);
        require(c.active()==2 && c.waiting()==7);
        // A dormant large tile must be invalidated when just one quadrant is reused.
        c.remove(8);
        c.commit(1,c.slot(1),pending);
        require(c.ready[8]<0 && c.ready[1]==16);
        var roomy=new DetailLayout(W,H,2048,48L<<20,table);
        var stable=new DetailCache(roomy);
        stable.track(7,all);
        for(int i:new int[]{7,2,8,5,3,4,0,1,6}) stable.commit(i,stable.slot(i),pending);
        require(stable.ready[0]==0 && stable.ready[8]==16 && stable.ready[7]==47);
    }
    static void range() {
        require(DetailRange.distance(-1,1080,1.428f)==32);
        require(DetailRange.distance(-1,2160,-1.428f)==32);
        require(DetailRange.distance(-1,2160,8)==136);
        require(DetailRange.distance(-1,2160,Float.NaN)==0);
        require(DetailRange.distance(-1,8192,1000)==512);
        require(DetailRange.distance(24,8192,1000)==24);
        require(DetailRange.distance(0,1080,1)==0);
        DetailRange lens=new DetailRange();
        Set<Long> pending=new HashSet<>();
        lens.move(0,0,0,32,pending);
        require(lens.active(1,2,0,0) && lens.active(2,-3,0,0));
        require(!lens.active(3,2,1,0) && !lens.active(4,0,-4,0));
        lens.bind(1,2,0,0,true);
        lens.bind(4,0,-4,0,false);
        lens.move(-12,0,0,32,pending);
        require(pending.isEmpty() && lens.active(1,2,0,0));
        lens.move(-13,0,0,32,pending);
        require(pending.equals(Set.of(1L)) && !lens.active(1,2,0,0));
        // The camera turns around before this section can be uploaded.
        lens.move(-8,0,0,32,pending);
        require(lens.active(1,2,0,0));
        pending.clear();
        lens.move(-8,0,0,128,pending);
        require(pending.equals(Set.of(4L)) && lens.active(4,0,-4,0));
        lens.bind(4,0,-4,0,true);
        lens.remove(1);
        pending.clear();
        lens.move(9_100_000,15,-11_000_000,32,pending);
        require(pending.equals(Set.of(4L)));
        lens.clear();
        pending.clear();
        lens.move(4,4,4,0,pending);
        require(pending.isEmpty() && lens.active(3,Integer.MAX_VALUE,0,0));
    }

    public static void main(String[] args) {
        range();
        var d=new DetailLayout(W,H,2048,24L<<20,sprites);
        require(d.slots==8 && d.rows==1024 && d.usedRows(0)==0);
        require(!DetailLayout.useProxies(0,299L<<20));
        require(!DetailLayout.useProxies(-1,(32L<<20)-1));
        require(DetailLayout.useProxies(-1,32L<<20));
        require(!DetailLayout.useProxies(1,0));
        for(int budget=1;budget<=23;budget++) {
            require(DetailLayout.useProxies(budget,299L<<20));
            require(DetailLayout.useProxies(budget,256L*256));
            var small=new DetailLayout(W,H,2048,(long)budget<<20,sprites);
            require(small.slots==0 && small.rows==0);
        }
        require(new DetailLayout(W,H,1023,96L<<20,sprites).slots==0);
        require(new DetailLayout(W,H,2048,48L<<20,sprites).slots==12);
        depth(d);
        mapping(d);
        lifetime(d);
        priority(d);
        facing(d);
        mixed();
        System.out.println("PASS block texture bounds, UV rotation, promotion, eviction and frozen capture");
    }
}
