import dev.spectralgi.api.MaterialGraph;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.SpectralExtension;
import java.nio.IntBuffer;
import java.util.Arrays;
import static dev.spectralgi.api.MaterialGraph.Input.*;
import static dev.spectralgi.api.MaterialGraph.Output;

/** Atlas graph contracts on the public SDK, no game classes or device. */
public class MaterialGraphTest {
    static void check(boolean b, String name) { if (!b) throw new AssertionError(name); }
    static void bad(Runnable op) {
        try { op.run(); }
        catch (IllegalArgumentException ok) { return; }
        throw new AssertionError("Invalid graph accepted");
    }
    static MaterialGraph graph() {
        check(SpectralExtension.API_VERSION>=3 && new SpectralExtension() {}
                .materialGraph("test:block/pottery").isEmpty(), "existing providers keep their material path");
        var b = new MaterialGraph.Builder();
        var x = b.input(U);
        var y = b.input(V);
        b.input(RED).abs().add(3).sin(); // unused branch
        var depth = b.parameter("depth",.3f,0,.8f);
        var h = x.multiply(.4f).add(y.multiply(.5f));
        var reflect = b.input(ALPHA).multiply(.04f);
        var graph = b.relief(h,depth)
             .output(Output.ROUGHNESS,b.input(U).multiply(.4f))
             .output(Output.REFLECTANCE,reflect)
             .output(Output.POROSITY,b.input(RED))
             .output(Output.EMISSION,b.input(BLUE))
             .output(Output.OCCLUSION,b.input(GREEN)).compile();
        check(x == b.input(U) && graph.nodeCount()==14, "shared and dead expressions");
        return graph;
    }
    static void gradient(MaterialGraph graph,int w,int h) {
        int count=w*h;
        var t = new MaterialTexture("unit",w,h,false,false,new int[count],new int[count],new int[count]);
        Arrays.fill(t.albedo(),0xffff80ff);
        var base=graph.instance();
        var flat=base.with("depth",0);
        check(flat.parent()==base.parent(), "immutable instance");
        base.bake(t);
        float inv=1f/(float)Math.sqrt(1+.12*.12+.15*.15);
        int x=Math.round((1-.12f*inv)*127.5f), y=Math.round((1-.15f*inv)*127.5f);
        for(int i=0;i<count;i++) {
            int n=t.normal()[i],s=t.specular()[i];
            check((n&255)==x && (n>>>8&255)==y, "UV derivative or border");
            check((n>>>16&255)==128 && (s>>>8)==0xfe400a, "LabPBR range");
            check((s&255)==Math.round(255*(1-.4f*((i%w+.5f)/w))),"roughness");
        }
        flat.bake(t);
        check((t.normal()[0]&65535)==0x8080, "flat normal");
        System.out.printf("PASS %dx%d normal %d %d%n",w,h,x,y);
    }
    static void borders() {
        var b = new MaterialGraph.Builder();
        var m = b.relief(b.input(RED),b.constant(.3f)).output(Output.ROUGHNESS,b.constant(.6f)).compile().instance();
        int[] colour = {0,0xff555555,0x00ffffff,0xffaaaaaa,0,0,0,0,0,0};
        int[] normal = new int[colour.length],spec = new int[colour.length];
        Arrays.fill(normal,0x1234abcd);
        Arrays.fill(spec,0x5bceef4c);
        var a=IntBuffer.wrap(colour).position(2);
        var s=IntBuffer.wrap(spec);
        var n=IntBuffer.wrap(normal);
        m.bake(3,1,1,5,true,false,a,s,n);
        check(normal[0]==0x1234abcd && normal[4]==0x1234abcd && a.position()==2,"strided region");
        check(normal[1]==0x55348080 && normal[3]==0xaa348080, "no gradient across cutouts");
        check(spec[2]==0x5bceef4c,"authored spec protected");
        int copy=normal[2];
        m.bake(3,1,1,5,false,true,a,s,n);
        check(normal[2]==copy && spec[2]==0x5bceef66, "authored normal and unselected channels protected");
        m.overrideAuthored(true).bake(1,1,3,5,true,true,a,s,n);
        check(normal[3]==0xaa348080 && spec[3]==0x5bceef66,"override");
        bad(()->m.bake(3,2,8,5,false,false,a,s,n));
        bad(()->m.bake(3,2,1,5,false,false,a,s,n.asReadOnlyBuffer()));
    }
    static void axes(int w,int h) {
        var b=new MaterialGraph.Builder();
        var p=b.parameter("rate",13,1,25);
        var v=b.input(V).multiply(p).sin().multiply(.4f).add(.5f);
        var u=b.input(U).multiply(.8f).add(.1f);
        var g=b.output(Output.ROUGHNESS,u.multiply(v))
                .output(Output.OCCLUSION,b.input(ROUGHNESS).multiply(v)).compile();
        int[] s=new int[w*h],n=new int[w*h];
        for(int mask=0;mask<4;mask++) {
            Arrays.fill(s,0xaabbcc31);
            Arrays.fill(n,0x11223344);
            var t=new MaterialTexture("axis",w,h,(mask&1)!=0,(mask&2)!=0,new int[w*h],s,n);
            g.instance().with("rate",17).bake(t);
            for(int y=0;y<h;y++) for(int x=0;x<w;x++) {
                float a=((x+.5f)/w)*.8f+.1f;
                float c=(float)Math.sin(((y+.5f)/h)*17)*.4f+.5f;
                int expectedS=(mask&1)!=0?49:Math.round(255*(1-a*c));
                int expectedN=(mask&2)!=0?34:Math.round((206/255f)*c*255);
                check((s[y*w+x]&255)==expectedS,"row or column reuse");
                check(((n[y*w+x]>>>16)&255)==expectedN,"authored input needed by another channel");
            }
        }
    }
    // A full cache of these intermediate U nodes exceeds the span
    // budget at 1024. Some intermediate nodes are also visible to
    // two-dimensional consumers. Test both the first and last operands.
    static void embroidery(int w) {
        int h=7;
        var g=new MaterialGraph.Builder();
        var u=g.input(U);
        var v=g.input(V);
        var x=u;
        var y=v;
        for (int i=0;i<24;i++) {
            x=x.add(.03125f).multiply(1.31f).sin();
            y=y.add(.15625f).multiply(1.15f).sin();
        }
        var field=x.multiply(v).add(y.multiply(u)).multiply(.48f);
        var m=g.output(Output.ROUGHNESS,field).output(Output.HEIGHT,x)
                .output(Output.OCCLUSION,y).compile().instance();
        var data=new MaterialTexture("embroidery",w,h,false,false,new int[w*h],new int[w*h],new int[w*h]);
        m.bake(data);
        for(int j=0;j<h;j++) for(int i=0;i<w;i++) {
            float a=(i+.5f)/w,b=(j+.5f)/h,c=a,d=b;
            for (int k=0;k<24;k++) {
                c=(float)Math.sin((c+.03125f)*1.31f);
                d=(float)Math.sin((d+.15625f)*1.15f);
            }
            int at=j*w+i;
            int rough=Math.round((1-(c*b+d*a)*.48f)*255);
            int expected=(Math.round(c*255)<<24)|(Math.round(d*255)<<16);
            check((data.specular()[at]&255)==rough,"mixed graph frontier");
            check(data.normal()[at]==expected,"ported row and column");
        }
    }
    public static void main(String[] args) {
        var graph = graph();
        gradient(graph,128,128);
        gradient(graph,257,93);
        gradient(graph,1024,1024);
        borders();
        axes(107,203);
        axes(1001,77);
        embroidery(95);
        embroidery(1024);
        embroidery(1043);
        bad(()->graph.instance().with("depth",Float.NaN));
        bad(()->graph.instance().with("depth",1));
        bad(()->graph.instance().with("typo",0));
        bad(()->new MaterialGraph.Builder().compile());
        var b = new MaterialGraph.Builder();
        var x = b.input(RED);
        bad(()->x.add(new MaterialGraph.Builder().input(U)));
        bad(()->x.smoothstep(.8f,.1f));
        bad(()->b.conductor(238));
        bad(()->b.output(Output.POROSITY,x).output(Output.SUBSURFACE,x).compile());
        var k=new MaterialGraph.Builder();
        bad(()->k.output(Output.NORMAL_X,k.input(RED)).compile());
        var m=new MaterialGraph.Builder().conductor(231).compile();
        var t=new MaterialTexture("m",1,1,false,false,new int[1],new int[1],new int[1]);
        m.instance().bake(t);
        check(t.specular()[0]==(231<<8),"constant conductor");
        System.out.println("PASS graph instances, source protection, closure, bounds and layout");
    }
}
