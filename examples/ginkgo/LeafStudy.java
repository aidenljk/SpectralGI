import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.VertexNormals;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.CRC32;

import static java.lang.Math.*;

/**
 * A macro lens for Evening Ginkgo. Replace only the nearest known leaf cards
 * in a saved shot. Each fan has a petiole, a fold, a twist and its own tilt.
 * The world, camera, lighting, distant cards and all existing maps stay intact.
 */
public final class LeafStudy {
    static final int STRIDE=100, W=256, H=192, BARK=16, MAX_CARDS=96;
    // CRC32 of the two RGBA masks in each of the four example packs.
    static final Set<Integer> GOLD=Set.of(0x9b1fe7ea,0x56fffac7,0x7fd12ec8,0xa58d971a);
    static final Set<Integer> AMBER=Set.of(0x57c221da,0x29e43c94,0x45f7eae6,0xe32f684d);

    // Same attachment points, bearings and opening angles as spray() in canopy.py.
    static final double[][] STEM={{.5,1},{.46,.81},{.53,.56},{.46,.33},{.51,.18}};
    static final double[][] BLADES={
        {1,.247,.794,-112,.200,49,.47},{1,.72,.815,98,.220,40,.87},{1,.47,.76,8,.224,51,.61},
        {2,.261,.60,-77,.249,47,.79},{2,.72,.64,70,.257,49,.38},{3,.24,.319,-41,.221,53,.87},
        {3,.68,.32,48,.286,46,.49},{2,.50,.48,-8,.207,47,.97},{3,.465,.255,-6,.218,50,.68}
    };
    record V(double x,double y,double z) {
        V plus(V b){return new V(x+b.x,y+b.y,z+b.z);}
        V minus(V b){return plus(b.scale(-1));}
        V scale(double k){return new V(x*k,y*k,z*k);}
        V cross(V b){return new V(y*b.z-z*b.y,z*b.x-x*b.z,x*b.y-y*b.x);}
        double length(){return sqrt(x*x+y*y+z*z);}
        V unit(){return scale(1/length());}
        V along(V dir,double step){return plus(dir.scale(step));}
        int packed(){return VertexNormals.pack(x,y,z);}
    }
    record Card(int section,int offset,int word,boolean amber,V base,V width,V up,double distance,long key) {}
    record Tile(int x,int y,int side) {}
    record Texture(int x,int y) {}
    final Map<Tile,Integer> hashes=new HashMap<>();
    final SceneSnapshot scene;
    final V camera;
    final int rows,columns,top;
    final double radius,amount;
    final Texture[] textures=new Texture[4];
    ByteBuffer out;
    int blades,sticks;
    static ByteBuffer bytes(int n){return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    LeafStudy(SceneSnapshot s,double radius,double amount) {
        scene=s;
        camera=new V(s.originX+s.camera[0],s.camera[1],s.originZ+s.camera[2]);
        rows=s.atlasUvRows>0?s.atlasUvRows:s.atlasH;
        top=s.atlasH;
        columns=min(4,s.atlasW/W);
        if (columns<1 || s.spec==null || s.normal==null)
            throw new IllegalArgumentException("Use a garden capture with LabPBR maps");
        if (!(radius>0 && radius<=3 && amount>=0 && amount<=2))
            throw new IllegalArgumentException("Radius in (0,3] and bend in [0,2] expected");
        this.radius=radius;
        this.amount=amount;
    }

    int crc(Tile tile) {
        CRC32 check=new CRC32();
        for(int j=0;j<tile.side;j++){
            int p=((tile.y+j)*scene.atlasW+tile.x)*4;
            check.update(scene.atlas.slice(p,tile.side*4));
        }
        return (int)check.getValue();
    }

    Card identify(int index,ByteBuffer q,int p,V origin) {
        int word=q.getInt(p+96);
        if ((word&0x7ff)!=0x704)return null; // true foliage mesh + material maps
        V[] a=new V[4];
        double u=0,v=0,u0=Double.POSITIVE_INFINITY,u1=0,v0=u0,v1=0;
        for(int k=0;k<4;k++){
            int j=p+k*24;
            a[k]=new V(q.getFloat(j),q.getFloat(j+4),q.getFloat(j+8));
            double r=q.getFloat(j+12)*scene.atlasW,t=q.getFloat(j+16)*rows;
            u+=r*.25; v+=t*.25;
            u0=min(u0,r);u1=max(u1,r);v0=min(v0,t);v1=max(v1,t);
        }
        V center=a[0].plus(a[2]).scale(.5).plus(origin);
        double d=center.minus(camera).length();
        if(d>radius)return null;
        int side=128;
        while(side<1024&&u1-u0>1.5*side)side*=2;
        if(max(abs(u1-u0-side),abs(v1-v0-side))>max(1.0,.02*side))return null;
        int x=(int)round(u-side*.5),y=(int)round(v-side*.5);
        if(x<0||y<0||x+side>scene.atlasW||y+side>top)return null;
        int hash=hashes.computeIfAbsent(new Tile(x,y,side),this::crc);
        if(!GOLD.contains(hash)&&!AMBER.contains(hash))return null;
        V[] pos=new V[4]; // lower left, lower right, upper left, upper right
        for(int k=0;k<4;k++){
            int j=p+k*24;
            int i=(q.getFloat(j+12)*scene.atlasW>u?1:0)+(q.getFloat(j+16)*rows<v?2:0);
            if(pos[i]!=null)return null;
            pos[i]=a[k];
        }
        V base=pos[0].plus(pos[1]).scale(.5),width=pos[1].minus(pos[0]),up=pos[2].minus(pos[0]);
        if(min(width.length(),up.length())<.55||max(width.length(),up.length())>.76)return null;
        if(pos[3].minus(pos[2]).minus(width).length()>.0001)return null;
        // Stable across reversed winding, section order and different camera positions.
        long key=round(center.x*4096)*73856093L ^ round(center.y*4096)*19349663L ^ round(center.z*4096)*83492791L;
        boolean amber=AMBER.contains(hash);
        return new Card(index,p,word,amber,base,amber?width.scale(-1):width,up,d,key);
    }

    static double open(double fraction) {
        double t=max(0,min(1,fraction));
        return t*t*(3-2*t);
    }

    // Smooth variations in autumn pigment. The rim loses colour unevenly.
    static double variation(double[][] field,double x,double y) {
        int i=(int)x,j=(int)y;
        double u=open(x-i),v=open(y-j);
        return (1-v)*((1-u)*field[j][i]+u*field[j][i+1])
                +v*((1-u)*field[j+1][i]+u*field[j+1][i+1]);
    }

    static int channel(double n){return (int)round(max(0,min(255,n)));}
    static int rgba(double r,double g,double b,int a){
        return channel(r)|channel(g)<<8|channel(b)<<16|a<<24;
    }
    ByteBuffer extend(ByteBuffer old,int height) {
        var data=bytes(Math.multiplyExact(scene.atlasW*height,4));
        data.put(old.duplicate().clear().limit(scene.atlasW*top*4));
        return data.clear();
    }
    // Four shared leaf textures in polar coordinates. Each radius from
    // the leaf base occupies one column. The cutout traces the lobed rim.
    int appendMaps() {
        int h=(4+columns-1)/columns*H+BARK;
        if((long)scene.atlasW*h*12>12L*1024*1024)throw new IllegalArgumentException("Use a compact atlas");
        scene.atlas=extend(scene.atlas,top+h);
        scene.spec=extend(scene.spec,top+h);
        scene.normal=extend(scene.normal,top+h);
        scene.atlasUvRows=rows;
        scene.pbrH=scene.atlasH=top+h;
        for(int i=0;i<4;i++) {
            Texture tile=textures[i]=new Texture((i%columns)*W,top+(i/columns)*H);
            var rng=new SplittableRandom(734+109*i);
            double[][] field=new double[H+1][W+1];
            for(double[] row:field)for(int k=0;k<row.length;k++)row[k]=rng.nextDouble(-1,1);
            for(int y=0;y<H;y++)for(int x=0;x<W;x++) {
                double u=2*(x+.5)/W-1,t=1-(y+.5)/H,r=t*1.07;
                // Four to six strands open into 32 to 48 narrow veins.
                // Each fork moves out from its parent, so there is no
                // seam where the finer lines appear.
                double a=u+.022*sin(4*r+i);
                double edge=.988-.139*u*u-(.23+.048*i)*exp(-abs(a)*17)
                        +.025*sin(18*u+i)+.014*cos(41*u-i)-.083*exp(-abs(a-.49)*29)
                        +.008*cos(77*u+5*i)+.004*sin(163*u+i);
                double groups=4+i%3;
                double path=(u+1)*.5*groups+.08*sin(4*u+i+3*r)+.025*sin(9*u-4*r);
                double cell=floor(path),delta=path-cell-.5;
                double jitter=.045*sin(59*cell+23*i);
                double split=.25*open((r-.075+jitter)/.26);
                double fine=.125*open((r-.3-jitter)/.21);
                double tip=.0625*open((r-.55+jitter)/.23);
                double err=1;
                for(int fork=0;fork<8;fork++){
                    double d=delta+((fork&1)==0?-split:split)
                            +((fork&2)==0?-fine:fine)+((fork&4)==0?-tip:tip);
                    if(abs(d)<abs(err))err=d;
                }
                double local=err*(18+46*r)*4.6/groups;
                double rib=exp(-local*local);
                double side=local*rib;
                double fold=sin(31*u+.46*sin(6*u-4*r)+i);
                double shade=variation(field,x*.041,y*.036);
                double speck=variation(field,x*.28,y*.35)+.56*variation(field,x*.73,y*.81);
                double rim=exp(-37*max(0,edge-r));
                double grain=.021*field[y][x];
                double value=.071+.137*i+.42*r+.034*fold+grain+.122*rim+.102*rib
                        +.044*shade+.016*speck;
                double rust=open((speck-.47)*1.75)*open((r-.53)*3);
                int p=((tile.y+y)*scene.atlasW+tile.x+x)*4;
                scene.atlas.putInt(p,rgba(167+129*value-19*rust,54+177*value-46*rust,
                        13+43*value+17*rim+17*rib-8*rust,r<edge?255:0));
                scene.spec.putInt(p,rgba(77+21*fold+15*rib,10,149+38*r-13*rib,255));
                scene.normal.putInt(p,rgba(128+12*fold+35*side,128+6*(.5-r)-4*speck,
                        255,channel(103+26*r+6*fold+22*rib)));
            }
        }
        for(int y=top+h-BARK;y<top+h;y++)for(int x=0;x<W;x++) {
            int p=(y*scene.atlasW+x)*4;
            double k=1+.07*sin(y*.5+x*.08)+.035*sin(y*47+x*.73);
            scene.atlas.putInt(p,rgba(142*k,89*k,32*k,255));
            scene.spec.putInt(p,rgba(62,10,128,255));
            scene.normal.putInt(p,rgba(128,128,255,128));
        }
        return h*scene.atlasW*12;
    }

    void vertex(V point,double x,double y,int tint){
        out.putFloat((float)point.x).putFloat((float)point.y).putFloat((float)point.z)
                .putFloat((float)(x/scene.atlasW)).putFloat((float)(y/rows)).putInt(tint);
    }

    static final int SIDES=6, SECTORS=12, BANDS=4;
    static final int PER_CARD=(STEM.length-1+BLADES.length)*2*(SIDES+4)+BLADES.length*SECTORS*BANDS;
    // Two planar quads close each hexagon, including the exposed tip.
    void cap(V[] ring,V axis,boolean first){
        int packed=axis.scale(first?-1:1).packed();
        for(int start=0;start<SIDES;start+=3){
            for(int j=0;j<4;j++){
                int k=(start+(first?3-j:j))%SIDES;
                double p=k*(2*PI/SIDES);
                vertex(ring[k],W*.5+6*cos(p),scene.atlasH-BARK*.5+6*sin(p),packed);
            }
            out.putInt(VertexNormals.material(0));
        }
    }
    void stick(V a,V b,double r,double s){
        V axis=b.minus(a).unit();
        V x=axis.cross(abs(axis.z)>.84?new V(0,1,0):new V(0,0,1)).unit(),y=axis.cross(x);
        // Embed both ends into adjacent pieces. No gaps under the fork.
        a=a.along(axis,-r*.65);
        b=b.along(axis,s*.65);
        V[] bottom=new V[SIDES],topRing=new V[SIDES];
        V n=x;
        for(int i=1;i<=SIDES;i++){
            double p=i*(2*PI/SIDES);
            V next=i==SIDES?x:x.scale(cos(p)).along(y,sin(p));
            double low=scene.atlasH-BARK+2.,high=scene.atlasH-2.;
            bottom[i-1]=a.along(n,r);
            topRing[i-1]=b.along(n,s);
            vertex(bottom[i-1],2,low,n.packed());
            vertex(a.along(next,r),2,high,next.packed());
            vertex(b.along(next,s),W-2,high,next.packed());
            vertex(topRing[i-1],W-2,low,n.packed());
            out.putInt(VertexNormals.material(0));
            n=next;
        }
        cap(bottom,axis,true);
        cap(topRing,axis,false);
        sticks++;
    }

    void shoot(V a,V b,V normal,double r,double s,double bow){
        V middle=a.plus(b).scale(.5).along(normal,bow);
        stick(a,middle,r,(r+s)*.5);
        stick(middle,b,(r+s)*.5,s);
    }

    void fanVertex(V p,Texture tile,int i,int j){
        vertex(p,tile.x+1+i*(W-2.)/SECTORS,tile.y+H-1-j*(H-2.)/BANDS,-1);
    }

    void blade(Card c,double[] fan,V joint,V normal,SplittableRandom rng) {
        double unit=.5*(c.width.length()+c.up.length());
        V ex=c.width.unit(),ey=c.up.unit();
        double depth=amount*rng.nextDouble(-.078,.078);
        V base=c.base.along(c.width,fan[1]-.5).along(c.up,1-fan[2]).along(normal,unit*depth);
        shoot(joint,base,normal,.0085*unit,.0065*unit,unit*.014);
        double angle=toRadians(fan[3]+(c.amber?6:0)+amount*rng.nextDouble(-6,6));
        double tilt=amount*rng.nextDouble(-.53,.53);
        V forward=ex.scale(sin(angle)).along(ey,cos(angle)).scale(cos(tilt)).along(normal,sin(tilt));
        V across=ex.scale(cos(angle)).along(ey,-sin(angle));
        V face=across.cross(forward).unit();
        double curl=amount*rng.nextDouble(-.27,.23),twist=amount*rng.nextDouble(-.34,.34);
        double pleat=amount*rng.nextDouble(.09,.24),open=toRadians(fan[5]);
        double radius=fan[4]*unit*(1+amount*rng.nextDouble(-.09,.08));
        int pat=(int)round((fan[6]*.56-(c.amber?.235:0)-.025)/.155+rng.nextDouble(-.26,.26));
        Texture tile=textures[max(0,min(3,pat))];
        V[][] points=new V[BANDS+1][SECTORS+1];
        for(int j=0;j<=BANDS;j++){
            double t=(double)j/BANDS,r=radius*(.009+1.061*t);
            for(int i=0;i<=SECTORS;i++){
                double u=2.*i/SECTORS-1,a=u*open*(.80+.20*t*(2-t));
                double fold=pleat*abs(u)+twist*u*(t+.22)+curl*(t-.4);
                // A nonzero inner ring inside the petiole avoids degenerate triangles.
                V ray=forward.scale(cos(a)).along(across,sin(a)).along(face,fold).unit();
                points[j][i]=base.along(ray,r).along(new V(0,-1,0),amount*.10*t*r);
            }
        }
        for(int j=0;j<BANDS;j++)for(int i=0;i<SECTORS;i++){
            fanVertex(points[j][i],tile,i,j);
            fanVertex(points[j][i+1],tile,i+1,j);
            fanVertex(points[j+1][i+1],tile,i+1,j+1);
            fanVertex(points[j+1][i],tile,i,j+1);
            out.putInt(c.word);
        }
        blades++;
    }

    void grow(Card card) {
        var rng=new SplittableRandom(card.key);
        V n=card.width.cross(card.up).unit();
        V[] p=new V[STEM.length];
        p[0]=card.base;
        for(int i=1;i<p.length;i++) {
            p[i]=card.base.along(card.width,STEM[i][0]-.5).along(card.up,1-STEM[i][1])
                    .along(n,rng.nextDouble(-.012,.012)*amount);
            double r=card.width.length()*(.023-.003*i);
            shoot(p[i-1],p[i],n,r,r*.86,.004*amount);
        }
        for(double[] b:BLADES)blade(card,b,p[(int)b[0]],n,rng);
    }

    void build(Path next) throws Exception {
        List<Card> cards=new ArrayList<>();
        for(int i=0;i<scene.sections.size();i++){
            var section=scene.sections.get(i);
            V origin=new V(section.x()*16,section.y()*16,section.z()*16);
            if(camera.minus(origin.plus(new V(8,8,8))).length()>radius+16)continue;
            ByteBuffer q=section.quads().duplicate().clear().order(ByteOrder.nativeOrder());
            for(int j=0;j<section.count();j++){
                Card c=identify(i,q,STRIDE*j,origin);
                if(c!=null)cards.add(c);
            }
        }
        if(cards.isEmpty())throw new IllegalArgumentException("No known full sprig inside the radius");
        cards.sort(Comparator.comparingDouble(Card::distance));
        var changes=new TreeMap<Integer,TreeMap<Integer,Card>>();
        for(Card c:cards.subList(0,min(MAX_CARDS,cards.size())))
            changes.computeIfAbsent(c.section,k->new TreeMap<>()).put(c.offset,c);
        int mapBytes=appendMaps();
        for(var edit:changes.entrySet()){
            var s=scene.sections.get(edit.getKey());
            int count=s.count()+(PER_CARD-1)*edit.getValue().size();
            out=bytes(count*STRIDE);
            var old=s.quads().duplicate().clear();
            int start=0;
            for(Card c:edit.getValue().values()){
                out.put(old.slice(start,c.offset-start));
                grow(c);
                start=c.offset+STRIDE;
            }
            out.put(old.slice(start,s.count()*STRIDE-start));
            if(out.hasRemaining())throw new AssertionError("Incomplete section");
            scene.sections.set(edit.getKey(),new SceneSnapshot.Section(s.x(),s.y(),s.z(),count,out.flip()));
        }
        int selected=blades/BLADES.length;
        if(Files.exists(next))throw new IllegalArgumentException("Choose a new file");
        scene.save(next);
        System.out.printf(Locale.ROOT,
                "within=%d replaced=%d blades=%d sticks=%d additionalQuads=%d addedMapBytes=%d%n",
                cards.size(),selected,blades,sticks,selected*(PER_CARD-1),mapBytes);
    }
    public static void main(String[] args) throws Exception {
        if(args.length<2||args.length>4)throw new IllegalArgumentException(
                "Expected source.sgscene new.sgscene [radiusBlocks] [bend]");
        var source=Path.of(args[0]);
        var next=Path.of(args[1]);
        if(Files.exists(next))throw new IllegalArgumentException("Choose a new file");
        var study=new LeafStudy(SceneSnapshot.load(source),
                args.length>2?Double.parseDouble(args[2]):1.45,
                args.length>3?Double.parseDouble(args[3]):1);
        study.build(next);
    }
}
