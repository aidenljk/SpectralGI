import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.*;
import example.Celadon;
import example.LanternPool;

import java.io.IOException;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import java.util.zip.ZipFile;

import static java.lang.Math.*;

/** Optional gallery for the two small extension projects. No Minecraft classes. */
public final class Studio {
    static final int SIDE = 128;
    static final double TAU = PI * 2;
    static final boolean FACETED = Boolean.getBoolean("kiln.flat");
    static final int WATER = 0x3f76e403;
    static final int PAPER = 5 | (1 << 17) | (2 << 8);
    // An optional portable sky program. These colours take part in reflections and diffuse light.
    static final GraphicsProgram TWILIGHT=GraphicsProgram.compile("""
            spectralgi 1
            let air = smoothstep(-.02,.19,dir.y)
            let rim = mix(vec3(.0018,.0048,.0077),vec3(.00012,.00046,.0016),air)
            sky = value * vec3(.16,.4,.8) + rim
            """);
    static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    record Point(double x, double y, double z) {
        Point add(Point p) { return offset(p.x,p.y,p.z); }
        Point offset(double i,double j,double k) { return new Point(x+i,y+j,z+k); }
        Point scale(double s) { return new Point(x*s,y*s,z*s); }
        Point cross(Point b) { return new Point(y*b.z-z*b.y,z*b.x-x*b.z,x*b.y-y*b.x); }
        Point unit() { return scale(1/sqrt(x*x+y*y+z*z)); }
        int pack() { return VertexNormals.pack(x,y,z); }
    }

    // Two independent extensions and a few plain, woven and grained finishes.
    enum Finish {
        JADE("cyan"), INK("blue"), IVORY("white"), AMBER("yellow"), PEACH("orange"),
        MIST(0x80c6bb,.20f), CREAM(0xe2daca,.21f), AZURE(0x194567,.18f),
        GILT(0xfffdf8,.23f,231), TEA(0x71500d,.07f), WALNUT(0x512a1e,.42f),
        LACQUER(0x352025,.21f), WOOD(0x9c704c,.54f), LINEN(0xede3d4,.78f),
        INDIGO(0x344c63,.68f), INKSTONE(0x2c302d,.54f), LEAF(0x577038,.55f),
        PAPER(0xefd6b3,.87f), RICE(0xfef6e7,.84f),
        PETAL(0xffbdd2,.42f), WHITE(0xfff1e5,.58f), PISTIL(0xe96f73,.48f),
        MATCHA(0xb1bc70,.72f), POLLEN(0xffbb47,.47f), CHARCOAL(0x121522,.63f);
        final String clay;
        final int rgb, f0;
        final float rough;
        Finish(String name) { clay=name; rgb=0; f0=10; rough=.65f; }
        Finish(int color,float rough) { this(color,rough,10); }
        Finish(int color,float rough,int f0) { clay=null; rgb=color; this.rough=rough; this.f0=f0; }
        int colour(int x,int y) {
            double gain = 1.;
            if(this==WOOD || this==WALNUT) {
                double q = (y + 2*sin(TAU*x/SIDE + .13*y) + sin(.009*x-.32*y));
                gain = .94+.075*sin(.57*q)+.05*sin(5*q)+.06*cos(1.13*q);
            }
            if(this==LINEN || this==INDIGO) {
                gain=(x%2==0?1:.94)*(y%2==0?.94:1);
                if(this==INDIGO) {
                    // Indigo waves in alternating rows of overlapping fans.
                    double u=(x+.5)/16., v=(y+.5)/8.;
                    double r=hypot(2*IEEEremainder(u+.5*floor(v),1),v-floor(v));
                    if(abs(r-.63)<.055 || abs(r-.87)<.045) gain*=1.17;
                }
            }
            if(this==MIST || this==AZURE || this==CREAM)
                gain=.977+.023*sin(y*.31+.21*cos(TAU*x/SIDE))+.016*cos(y*1.78);
            int r=(int)min(255,gain*(rgb>>16)),g=(int)min(255,gain*(rgb>>8&255)),b=(int)min(255,gain*(rgb&255));
            return (r<<16)|(g<<8)|b;
        }
    }
    final SceneSnapshot s=new SceneSnapshot();
    final ByteBuffer quads=bytes(28_000*100);
    static final Finish[] swatches=Finish.values();
    static final Celadon kiln=new Celadon();
    static final LanternPool lantern=new LanternPool();

    void textures(ZipFile palette) throws IOException {
        int w=s.atlasW=s.pbrW=SIDE*swatches.length;
        int h=s.atlasH=s.pbrH=s.atlasUvRows=SIDE;
        s.atlas=bytes(4*w*h); s.spec=bytes(4*w*h); s.normal=bytes(4*w*h);
        for(Finish f:swatches) {
            String name=f.clay+"_terracotta";
            String id="minecraft:block/"+name;
            var png=f.clay==null?null:ImageIO.read(palette.getInputStream(palette.getEntry(
                    "assets/minecraft/textures/block/"+name+".png")));
            int[] a=new int[SIDE*SIDE], p=new int[a.length], n=new int[a.length];
            for(int y=0;y<SIDE;y++) for(int x=0;x<SIDE;x++) {
                int rgb=png==null?f.colour(x,y):png.getRGB(x*png.getWidth()/SIDE,y*png.getHeight()/SIDE);
                int i=y*SIDE+x;
                a[i]=MaterialTexture.rgba(rgb>>16&255,rgb>>8&255,rgb&255,255);
                int trans=f==Finish.PETAL?215:f==Finish.LEAF?177:f==Finish.WHITE?155:0;
                p[i]=MaterialTexture.spec(f.rough,f.f0,trans,0);
                n[i]=0xffff8080;
            }
            if(png!=null) {
                var sprite=new MaterialTexture(id,SIDE,SIDE,false,false,a,p,n);
                kiln.materialGraph(id).or(()->lantern.materialGraph(id)).orElseThrow().bake(sprite);
            }
            for(int y=0;y<SIDE;y++) {
                int start=(w*y+f.ordinal()*SIDE)*4;
                s.atlas.asIntBuffer().put(start/4,a,y*SIDE,SIDE);
                s.spec.asIntBuffer().put(start/4,p,y*SIDE,SIDE);
                s.normal.asIntBuffer().put(start/4,n,y*SIDE,SIDE);
            }
        }
    }
    void vertex(Finish f,Point v,double u,double t,Point normal) {
        double du=(u*(SIDE-1)+.5)/SIDE, dv=(t*(SIDE-1)+.5)/SIDE;
        quads.putFloat((float)v.x).putFloat((float)v.y).putFloat((float)v.z)
                .putFloat((float)((f.ordinal()+du)/swatches.length)).putFloat((float)dv)
                .putInt(normal==null || FACETED?-1:normal.pack());
    }
    void surface(Finish f,int word,Point a,Point b,Point c,Point d) {
        vertex(f,a,0,1,null); vertex(f,b,1,1,null); vertex(f,c,1,0,null); vertex(f,d,0,0,null);
        quads.putInt(word);
    }
    void box(Finish f,double x,double y,double z,double dx,double dy,double dz) {
        Point a=new Point(x-dx*.5,y,z-dz*.5),b=a.offset(dx,0,0),c=b.offset(0,0,dz),d=a.offset(0,0,dz);
        Point e=a.offset(0,dy,0),g=c.offset(0,dy,0),h=d.offset(0,dy,0),k=b.offset(0,dy,0);
        int word=f==Finish.AMBER || f==Finish.PEACH?PAPER:0;
        surface(f,word,d,c,g,h); surface(f,word,b,a,e,k);
        surface(f,word,a,d,h,e); surface(f,word,c,b,k,g);
        surface(f,0,h,g,k,e); surface(f,0,a,b,c,d);
    }
    void strip(Finish f,Point a,Point b,Point c,Point d,Point na,Point nb,Point nc,Point nd,
               double u,double v,double t,double w) {
        vertex(f,a,u,t,na); vertex(f,b,u,w,nb); vertex(f,c,v,w,nc); vertex(f,d,v,t,nd);
        quads.putInt(FACETED?0:VertexNormals.material(0));
    }

    // Turn one radial profile on a lathe. Each consecutive pair is a band.
    // Normals agree across faces and across the texture seam at 2 pi.
    record Ring(double radius,double height,Finish finish) {}
    static Ring ring(double r,double y,Finish f) { return new Ring(r,y,f); }
    void turn(Point o,int sides,int repeats,Ring... rings) {
        int steps=sides/repeats;
        for(int i=0;i<sides;i++) {
            double u=TAU*i/sides,v=TAU*((i+1)%sides)/sides;
            Point p=new Point(cos(u),0,sin(u)), q=new Point(cos(v),0,sin(v));
            Point a=null,b=null,n0=null,n1=null;
            for(int j=0;j<rings.length;j++) {
                Ring r=rings[j], prev=rings[max(0,j-1)], next=rings[min(rings.length-1,j+1)];
                double dh=next.height-prev.height, dr=next.radius-prev.radius;
                Point m0=p.scale(dh).offset(0,-dr,0),m1=q.scale(dh).offset(0,-dr,0);
                Point c=o.add(p.scale(r.radius)).offset(0,r.height,0);
                Point d=o.add(q.scale(r.radius)).offset(0,r.height,0);
                if (j!=0) strip(prev.finish,a,c,d,b,n0,m0,m1,n1,(double)(i%steps)/steps,(i%steps+1.)/steps,1,0);
                a=c; b=d; n0=m0; n1=m1;
            }
        }
    }
    // A shape with elliptical cross sections, also used for small leaves and petals.
    void shape(Finish f,Point centre,Point axis,Point tangent,double depth,int sides,int rows,boolean rounded) {
        Point n=axis.cross(tangent).unit();
        double r=sqrt(tangent.x*tangent.x+tangent.y*tangent.y+tangent.z*tangent.z);
        Point b=n.cross(axis).unit().scale(r),c=n.scale(depth);
        double len2=axis.x*axis.x+axis.y*axis.y+axis.z*axis.z;
        for(int k=0;k<sides;k++) {
            double u=TAU*k/sides,v=TAU*((k+1)%sides)/sides;
            Point r0=b.scale(cos(u)).add(c.scale(sin(u))), r1=b.scale(cos(v)).add(c.scale(sin(v)));
            Point n0=b.scale(cos(u)/(r*r)).add(c.scale(sin(u)/(depth*depth)));
            Point n1=b.scale(cos(v)/(r*r)).add(c.scale(sin(v)/(depth*depth)));
            Point lo=null,hi=null,ln=null,hn=null;
            for(int j=0;j<=rows;j++) {
                double a=PI*j/rows-PI*.5, g=rounded?sin(a):(j==0?-1:1), s=rounded?max(0.,cos(a)):1;
                Point at=centre.add(axis.scale(g));
                Point ax=rounded?axis.scale(g/len2):axis.scale(0);
                Point p=at.add(r0.scale(s)),q=at.add(r1.scale(s));
                Point pn=ax.add(n0.scale(s)),qn=ax.add(n1.scale(s));
                if(j>0) strip(f,lo,hi,q,p,ln,hn,qn,pn,0,1,1,0);
                lo=p; hi=q; ln=pn; hn=qn;
            }
        }
    }
    void oval(Finish f,Point c,double x,double y,double z) {
        shape(f,c,new Point(0,y,0),new Point(x,0,0),z,24,10,true);
    }
    void stem(Finish f,Point a,Point b,double r) {
        Point axis=b.add(a.scale(-1)).scale(.5);
        Point u=axis.cross(abs(axis.y)>.85*sqrt(axis.x*axis.x+axis.y*axis.y+axis.z*axis.z)
                           ?new Point(1,0,0):new Point(0,1,0));
        shape(f,a.add(axis),axis,u.unit().scale(r),r,8,1,false);
    }
    // Bent blades with a shallow crease. Both strips share a spine
    // and carry the same normals into the next longitudinal segment.
    void blade(Point root,double height,double run,double angle) {
        Point along=new Point(cos(angle),0,sin(angle));
        Point across=new Point(-sin(angle),0,cos(angle));
        Point a=null,b=null,c=null,na=null,nb=null,nc=null;
        for(int i=0;i<=8;i++) {
            double t=i/8.;
            double half=(.002+.014*sqrt(1-t)*(.52+sin(PI*t)))*height/.47;
            Point curve=root.add(along.scale(run*t*t)).offset(0,height*t*(1.29-.42*t),0);
            Point tangent=along.scale(2*run*t).offset(0,height*(1.29-.84*t),0);
            Point normal=across.cross(tangent).unit();
            Point left=curve.add(across.scale(-half)),right=curve.add(across.scale(half));
            Point ridge=curve.add(normal.scale(.36*half));
            Point nl=normal.add(across.scale(-.47)),nr=normal.add(across.scale(.47));
            if(i>0) {
                strip(Finish.LEAF,a,b,ridge,left,na,nb,normal,nl,t-.125,t,0,.5);
                strip(Finish.LEAF,b,c,right,ridge,nb,nc,nr,normal,t-.125,t,.5,1);
            }
            a=left; b=ridge; c=right; na=nl; nb=normal; nc=nr;
        }
    }
    void blossom(Point p,double phase,double size) {
        for(int i=0;i<5;i++) {
            double a=phase+TAU*i/5;
            Point ray=new Point(cos(a),.89*sin(a),-.42*sin(a)).scale(.051*size);
            Point edge=new Point(-sin(a),cos(a)*.89,-cos(a)*.42).scale(.032*size);
            shape(i%3==1?Finish.WHITE:Finish.PETAL,p.add(ray.scale(.86)),
                  ray.offset(0,.003,.013),edge,.008*size,8,5,true);
        }
        oval(Finish.PISTIL,p.offset(0,.006,.01),.016*size,.016*size,.012*size);
        for(int i=0;i<7;i++) {
            double a=phase+i*TAU/7;
            Point q=p.add(new Point(.023*cos(a),.009+.021*sin(a),.035-.008*sin(a)).scale(size));
            stem(Finish.GILT,p,q,.0015*size);
            double d=.0044*size;
            shape(Finish.POLLEN,q,new Point(0,d,0),new Point(d,0,0),d,6,4,true);
        }
    }
    void spray(Point branch,Point tip,double phase,double size) {
        stem(Finish.WALNUT,branch,tip,.004);
        blossom(tip,phase,size);
    }
    // Tapered stems. Return the third node so small sprays can grow
    // from a bend instead of emerging through another flower.
    Point twig(Point start, Point end, int leaves) {
        Point span=end.add(start.scale(-1));
        Point bend=new Point(-span.y,span.x,-span.z).scale(.087*sin(8*end.x+5*end.y));
        Point prev=start,third=start;
        for(int i=1;i<=6;i++) {
            double t=i/6.;
            Point node=start.add(span.scale(t)).add(bend.scale(4*t*(1-t)));
            double r=.011-.006*t;
            stem(Finish.WALNUT,prev,node,r);
            if(i<6) shape(Finish.WALNUT,node,new Point(0,r,0),new Point(r,0,0),r,8,4,true);
            if(i==3) third=node;
            if(i<=leaves) {
                double side=(i&1)==0?1:-1;
                Point dir=new Point(.047*side,.058*sin(3*t+end.x)+.011,.041*sin(i*7+end.z));
                shape(Finish.LEAF,node.add(dir),dir,new Point(.004,.022,-.012),.003,8,5,true);
            }
            prev=node;
        }
        return third;
    }
    void tea() {
        var gold=Finish.GILT;
        var jade=Finish.MIST;
        var cream=Finish.CREAM;
        var ink=Finish.AZURE;
        // Timber sill and indigo runner. A row of battens throws lines across the cloth.
        for(int i=-7;i<=7;i++) box(Finish.WOOD,0,-.05,i*.327,5,.05,.325);
        box(Finish.INDIGO,-.21,.001,-.3,1.96,.006,3.98);
        for(double x:new double[]{-1.164,-1.135,.715,.743}) box(Finish.LINEN,x,.007,-.3,.006,.0008,3.98);
        box(Finish.PAPER,0,-.2,-1.77,9,4,.08);
        box(Finish.WOOD,-2.69,-.2,-1.64,.52,4,.05);
        box(Finish.PAPER,-2.79,-.2,.34,.07,.83,5);
        box(Finish.RICE,2.64,-.2,.7,.08,4,4.92);
        box(Finish.RICE,0,0,3.47,6,2,.08);
        for(int i=-6;i<=6;i++) box(Finish.WOOD,.454*i,-.2,-1.64,.032,4,.035);
        for(int i=0;i<5;i++) box(Finish.WOOD,0,.57*i,-1.67,6,.026,.04);
        for(int i=-3;i<=4;i++) box(Finish.WALNUT,-1.83,0,.65*i,.07,3.5,.066);
        // A gilded bottle, with the ceramic stamp only on the broad central ring.
        Point base=new Point(-.50,.008,-.28);
        turn(base,96,6,
            ring(0,0,ink),ring(.175,0,ink),ring(.18,.013,gold),ring(.18,.027,jade),
            ring(.203,.05,jade),ring(.236,.114,Finish.JADE),ring(.291,.363,jade),
            ring(.29,.411,jade),ring(.281,.484,jade),ring(.246,.563,jade),ring(.189,.625,jade),
            ring(.136,.668,jade),ring(.096,.713,jade),ring(.075,.775,jade),ring(.073,.851,jade),
            ring(.081,.903,gold),ring(.082,.917,gold),ring(.063,.917,ink),ring(.063,.875,ink),
            ring(.06,.66,ink),ring(0,.65,ink));
        Point root=base.offset(.01,.82,0), fork=root.offset(-.034,.36,.012);
        stem(Finish.WALNUT,root,fork,.011);
        Point l=fork.offset(-.52,.197,-.1), r=fork.offset(.455,.274,-.014), h=fork.offset(.048,.424,-.074);
        twig(fork,l,4); twig(fork,r,5); twig(fork,h,5);
        blossom(l,.44,.77); spray(l,l.offset(.11,.046,.013),-.17,.93);
        spray(fork,fork.offset(.24,.117,.013),1.13,.97); blossom(r,.38,.84);
        blossom(h,.1,.73); spray(h,h.offset(-.036,-.136,.069),.7,.98);
        spray(fork,fork.offset(-.074,.044,.014),1.63,.78);

        // Tea bowl, foot, glaze, thin enamel line and a meniscus.
        Point cup=new Point(.225,.008,.286);
        turn(cup,96,8,ring(0,0,ink),ring(.119,0,ink),ring(.123,.024,gold),
                ring(.124,.034,ink),ring(.145,.044,ink),ring(.19,.068,ink),
                ring(.223,.097,Finish.INK),ring(.286,.288,ink),
                ring(.289,.319,gold),ring(.285,.328,gold),ring(.272,.328,cream),
                ring(.264,.312,cream),ring(.209,.121,cream),ring(.167,.089,cream),ring(0,.083,cream));
        turn(cup,96,1,ring(.257,.291,Finish.TEA),ring(.25,.288,Finish.TEA),ring(0,.288,Finish.TEA));

        // A stack of sweets on a small plate.
        Point dish=new Point(.947,.001,-.32);
        turn(dish,80,8,ring(0,0,ink),ring(.207,0,ink),ring(.23,.033,cream),
                ring(.326,.078,gold),ring(.338,.087,gold),ring(.332,.096,cream),
                ring(.27,.072,cream),ring(.203,.05,cream),ring(0,.05,cream));
        oval(Finish.WHITE,dish.offset(-.11,.135,.088),.114,.088,.112);
        oval(Finish.PETAL,dish.offset(.108,.135,.05),.113,.088,.112);
        oval(Finish.WHITE,dish.offset(-.012,.135,-.102),.113,.088,.112);
        oval(Finish.MATCHA,dish.offset(-.012,.268,.015),.115,.09,.115);
        for(int i=0;i<7;i++) {
            double d=i*.123;
            Point at=new Point(-.84+d,.018,.52+.127*sin(i*1.73));
            shape(Finish.PETAL, at,new Point(.054*cos(4*i),0,.044*sin(4*i)),
                    new Point(-.025*sin(4*i),0,.025*cos(4*i)),.005,10,5,true);
        }
        sun(new Point(.694,1.39,3.18),new Point(0,.747,0),35.5,new Point(-.63,.71,.78),false);
    }
    void lamp(double x,double z,double size,Finish shade) {
        double d=size*1.23;
        box(Finish.WALNUT,x,-size*.12,z,d,.21*size,d);
        box(Finish.GILT,x,size*.09,z,d,.025*size,d);
        box(shade,x,size*.115,z,size,size,size);
        for(int a:new int[]{-1,1}) for(int b:new int[]{-1,1})
            box(Finish.LACQUER,x+.49*size*a,size*.115,z+.49*size*b,.068*size,size,.068*size);
        box(Finish.GILT,x,1.115*size,z,d,.025*size,d);
        box(Finish.WALNUT,x,1.14*size,z,d,.09*size,d);
        box(Finish.LACQUER,x,1.23*size,z,.96*size,.06*size,.96*size);
        oval(Finish.GILT,new Point(x,1.34*size,z),.072*size,.075*size,.072*size);
    }

    Point gate(double r,double a,double z) {
        return new Point(1.17+r*cos(a),1.16+r*sin(a),z-6.72);
    }
    void arch() {
        int count=64;
        for(int i=0;i<count;i++) {
            double u=TAU*i/count,v=TAU*(i+1)/count;
            Point p=gate(1.81,u,0), q=gate(1.81,v,0), r=gate(1.96,v,0), t=gate(1.96,u,0);
            surface(Finish.LACQUER,0,p,t,r,q);
            surface(Finish.GILT,0,p,q,gate(1.81,v,-.065),gate(1.81,u,-.065));
            surface(Finish.WALNUT,0,gate(1.81,u,-.065),gate(1.81,v,-.065),
                    gate(1.81,v,-.4),gate(1.81,u,-.4));
            surface(Finish.LACQUER,0,t,gate(1.96,u,-.4),gate(1.96,v,-.4),r);
        }
    }

    void pond() {
        for(int x=-10;x<10;x++) for(int z=-19;z<11;z++)
            surface(Finish.MIST,WATER,new Point(x,0,z+1),new Point(x+1,0,z+1),
                    new Point(x+1,0,z),new Point(x,0,z));
        box(Finish.INKSTONE,0,-1.87,-3,46,.25,49);
        box(Finish.INKSTONE,0,-2,-19,20,2.12,.53);
        arch();
        // A few low lily pads. The rim rises as it curves away from the pool.
        for(int i=0;i<11;i++) {
            double angle=TAU*i*.618, width=.156+.064*sin(i*.89);
            double x=i<4?-1.89+.34*cos(i*1.6):.96+.67*cos(i*1.71);
            double z=i<4?.24+.89*sin(i*1.6):1.16+.64*sin(i*1.71)+.53*sin(i*.77);
            Point middle=new Point(x,.007,z),last=null;
            for(int j=0;j<=25;j++) {
                double a=angle+j*(TAU-.32)/25;
                double r=width*(1+.041*sin(5*a+i));
                Point edge=middle.offset(r*cos(a),.015+.006*cos(7*a),.88*r*sin(a));
                if(j>0) surface(Finish.LEAF,0,middle.scale(.98).add(edge.scale(.02)),
                        edge,last,middle.scale(.98).add(last.scale(.02)));
                last=edge;
            }
        }
        // Stagger the two pigments so each reflection has its own space.
        lamp(-1.084,.53,.77,Finish.AMBER);
        lamp(.15,-.97,.48,Finish.PEACH);
        lamp(2.31,-2.53,.42,Finish.AMBER);
        lamp(-2.99,-3.8,.34,Finish.PEACH);
        lamp(-3.86,-5.37,.27,Finish.AMBER);
        // The lantern just outside the frame also lights the near branch.
        lamp(-3.16,2.47,1.21,Finish.AMBER);
        // Diffuse light through a paper screen above the blossom.
        int screen=5 | (1<<8);
        surface(Finish.PAPER,screen,new Point(-1.99,2.29,1.43),new Point(-.84,2.29,1.43),
                new Point(-.84,2.29,2.51),new Point(-1.99,2.29,2.51));
        // A long, warm screen outside the frame grazes the petals and
        // the tops of the reeds. Both cards are real area lights.
        surface(Finish.PAPER,screen,new Point(-1.1,2.39,3.57),new Point(2.11,2.39,3.57),
                new Point(2.11,2.39,4.12),new Point(-1.1,2.39,4.12));
        for(int i=0;i<28;i++) {
            double x=(i-13)*.88,h=.73+.52*sin(i*.57)+.42*cos(i*.7);
            if(x<-.5 || x>3.2)
                oval(Finish.CHARCOAL,new Point(x,.11,-6.6+.75*cos(4*i)),1.,h,.88);
        }
        for(int j=0;j<3;j++) {
            double z=-28-j*52;
            Point last=null;
            for(int i=0;i<=280;i++) {
                double x=-z*(i-140)*.0037;
                double a=atan(x/(8.7-z));
                double h=.86+(8.7-z)*(.010*j+.106*abs(sin(4.4*(a-.078)+.067*(j-1)))
                        +.006*sin(89*a+2*j)+.002*cos(222*a)+.0013*sin(548*a));
                Point top=new Point(x,h,z);
                if(i>0) surface(j==0?Finish.CHARCOAL:Finish.INDIGO,0,new Point(last.x,-3,z),new Point(x,-3,z),top,last);
                last=top;
            }
        }
        // A few lights at the far bank.
        for(double x:new double[]{-6.6,-4.1,-3.83,-.36,.28,.51,.86,3.32,3.79,4.12,4.34,7.52}) {
            double z=-17+.55*cos(9*x);
            double y=.22+.31*abs(sin(3*x));
            double w=.14+.048*cos(4*x);
            surface(x>.3 && x<1?Finish.PEACH:Finish.AMBER,PAPER,new Point(x,y,z),new Point(x+w,y,z),
                    new Point(x+w,y+w,z),new Point(x,y+w,z));
        }
        // A small foreground bank and a flowering branch.
        oval(Finish.INKSTONE,new Point(2.62,-.355,2.16),1.21,.67,.77);
        oval(Finish.CHARCOAL,new Point(1.83,-.155,2.77),.68,.34,.42);
        Point stem=new Point(-3.61,1.91,1.5),fork=new Point(-1.72,1.54,1.22);
        Point joint=stem.add(fork).scale(.5).offset(.01,.074,-.026);
        stem(Finish.WALNUT,stem,joint,.044);
        stem(Finish.WALNUT,joint,fork,.028);
        oval(Finish.WALNUT,joint,.045,.045,.045);
        oval(Finish.WALNUT,fork,.029,.029,.029);
        Point head=fork.offset(.71,-.18,-.31);
        twig(fork,head,5);
        Point tip=fork.offset(.49,.415,-.41);
        Point jointBud=twig(fork,tip,3); blossom(tip,.37,.61);
        blossom(head,.5,.87); spray(head,head.offset(-.16,.066,.02),-.02,1.1);
        blossom(fork,.1,1.14);
        Point low=fork.offset(.32,-.28,.119);
        Point knot=twig(fork,low,2);
        blossom(low,.47,.69);
        spray(knot,low.offset(.11,.062,.01),1.2,.46);
        spray(jointBud,tip.offset(-.211,-.049,.17),1.4,.67);
        for(int i=0;i<5;i++) {
            Point bud=fork.offset(-.57+.188*i,.14+.14*sin(i*2.6),-.41*sin(i*.65));
            twig(fork,bud,3); blossom(bud,i*.39,.84+.23*cos(i*1.3));
        }
        for(int i=0;i<35;i++) {
            double d=sin(2.4*i);
            Point root=new Point(1.89+.69*d,-.04,2.21+.42*cos(7.1*i));
            blade(root,.51+.26*sin(i*1.6),.28+.13*cos(1.9*i),i*2.03);
            if(i%7==3) {
                double h=.56+.14*cos(i*1.71);
                Point tilt=new Point(.17*cos(i*.81),h,.08*sin(i));
                Point top=root.add(tilt);
                stem(Finish.LEAF,root,top,.008);
                shape(Finish.WALNUT,top,tilt.scale(.145),new Point(.021,0,0),.02,8,6,true);
                stem(Finish.WALNUT,top,top.add(tilt.scale(.211)),.002);
            }
        }
        for(int i=0;i<26;i++) {
            double a=i*2.4;
            Point c=new Point(-.25+1.99*sin(a),.009,1.91*cos(i*.97)+.47);
            shape(i%4==0?Finish.WHITE:Finish.PETAL,c,new Point(.059*cos(i),.006,.058*sin(i)),
                    new Point(-.032*sin(i),.007*cos(a),.032*cos(i)),.011,8,4,true);
        }
        // The moon stays at its angular size. Framing is done in the lens.
        sun(new Point(0,.86,8.7),new Point(0,.88,-1.02),19.5,new Point(-.076,-.062,1),true);
    }
    void sun(Point from,Point aim,double vfov,Point direction,boolean night) {
        float[] camera=new float[32];
        Point delta=aim.add(from.scale(-1));
        new CameraTrack.Key(0,from.x,64+from.y,from.z,toDegrees(atan2(-delta.x,delta.z)),
                toDegrees(atan2(-delta.y,hypot(delta.x,delta.z))),vfov).apply(camera,0,0);
        camera[13]=16f/9;
        camera[18]=dayClock(night); camera[23]=512; camera[29]=1;
        s.exposure=night?18f:.47f;
        Environment lighting=Environment.from(camera).sky(true,night?2:2.9f)
                .sun((float)direction.x,(float)direction.y,(float)direction.z,night?0:1,night?.32f:0)
                .night(1,0).moonDiameter(.52f).moonPhase(0).perceptualDisplay(true)
                .highlights(1).darkAdaptation(false).daylightBalance(true).aerialPerspective(true)
                .exposure(0,s.exposure).wind(.92f,night?2.56f:.65f);
        if(night) lantern.environment(new SpectralExtension.Frame("minecraft:overworld",13100,0,
                from.x,64+from.y,from.z,0,0,0,0,false,true),lighting);
        if(night) lighting.waterGeometry(2).waves(true,.55f).waveSpectrum(true)
                .impact(-.58f,64,1.71f,.89f,.25f).impact(.88f,64,1.25f,.57f,.31f);
        s.camera=night?TWILIGHT.apply(lighting.snapshot()):lighting.snapshot();
        s.width=1920; s.height=1080;
    }
    static float dayClock(boolean night) { return night?655:165; }

    // A water tile has to belong to its actual chunk for wind and impact queries.
    record Chunk(int x,int z) {}
    void sections() {
        var batches=new LinkedHashMap<Chunk,ArrayList<Integer>>();
        for(int i=0;i<quads.position();i+=100) {
            float x=0,z=0;
            for(int v=0;v<4;v++) {
                x+=quads.getFloat(i+v*24);
                z+=quads.getFloat(i+v*24+8);
            }
            var key=new Chunk((int)floor(x/64),(int)floor(z/64));
            batches.computeIfAbsent(key,k->new ArrayList<>()).add(i);
        }
        batches.forEach((cell,faces)->{
            var data=bytes(100*faces.size());
            for(int i:faces) {
                int base=data.position();
                data.put(quads.slice(i,100));
                for(int v=0;v<4;v++) {
                    int offset=base+24*v;
                    data.putFloat(offset,data.getFloat(offset)-16*cell.x);
                    data.putFloat(offset+8,data.getFloat(offset+8)-16*cell.z);
                }
            }
            s.sections.add(new SceneSnapshot.Section(cell.x,4,cell.z,faces.size(),data.flip()));
        });
    }
    void make(boolean night,Path target,ZipFile palette) throws IOException {
        textures(palette);
        if(night) pond(); else tea();
        int count=quads.position()/100;
        sections();
        s.save(target);
        System.out.printf("%s | %d quads, %s shading%n",target,count,FACETED?"flat":"smooth");
    }

    public static void main(String[] args) throws IOException {
        if(args.length!=2) throw new IllegalArgumentException("Studio <Kiln.zip> <output directory>");
        try(var z=new ZipFile(args[0])) {
            var path=Files.createDirectories(Path.of(args[1]));
            new Studio().make(false,path.resolve("tea.sgscene"),z);
            new Studio().make(true,path.resolve("pond.sgscene"),z);
        }
    }
}
