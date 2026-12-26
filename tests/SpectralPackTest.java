import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Raw-film checks for user-defined spectral lights, media and strategy probabilities.
 *  The expected colours are independent double-precision midpoint integrals of
 *  the linearly interpolated CIE table at 0.001 nm, using the renderer's E white point. */
public final class SpectralPackTest {
    static final int W=64,H=40,N=W*H,LAMP=5|(24<<8);
    static final double[] WHITE={1,1,1}, GREEN={-.145852258,.462053981,-.040821786},
            WARM={1.702446563,.852180143,.186840161}, CYAN={.142898088,.666761375,.854036518};
    static final String LINE="illuminant=source.z*exp(-pow((lambda-535)/19,2))";
    static final String THERMAL="illuminant=source.z*blackbody(2600)";
    static final String CYAN_WATER="water=vec3(.1+.7*exp(-pow((lambda-630)/60,2)),0,0)";
    static final ByteBuffer FILM=mem(16*N);
    static ByteBuffer mem(int size) {return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());}
    static void quad(ByteBuffer b,float y,float span,boolean up,int material) {
        for(int i=0;i<4;i++) b.putFloat(i>=2?span:-span).putFloat(y).putFloat((i==0||i==3)==up?-span:span)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(material);
    }
    static void setup(String geometry) {
        NativeBridge.reset(); NativeBridge.offlineReset();
        ByteBuffer white=mem(4).putInt(0,-1);
        NativeBridge.atlas(1,1,white); NativeBridge.offlineAtlas(1,1,white);
        var b=mem(200);
        if(geometry.equals("bounce")) {
            quad(b,0,8,true,0);
            quad(b,4,1.4f,false,LAMP);
        } else if(!geometry.equals("sky")) {
            quad(b,0,geometry.equals("spot")?.65f:5,true,LAMP);
            if(geometry.equals("exit")) quad(b,1,8,false,3);
        }
        if(b.position()>0) {
            int n=b.position()/100;
            NativeBridge.section(0,0,0,b.flip(),n);
            NativeBridge.offlineSection(0,0,0,b.rewind(),n);
        }
    }
    static double[] measure(String what,String source,boolean water,int mode,int count) throws Exception {
        String label=what+" "+(mode<0?mode==-2?"CPU":"live":"mode "+mode);
        // Isolate direct paths. Emitting quads also reflect the sky and
        // can see their own reflection at a dielectric interface.
        if(!what.equals("bounce") && !what.equals("sky")) {
            source+="\nbsdf=0";
            if(!source.contains("illuminant=")) source+="\nilluminant=source.z";
        }
        GraphicsProgram pack=GraphicsProgram.compile("spectralgi 1\n"+source);
        if (!pack.requiresSpectralWalk()) throw new AssertionError("wrong dispatch for "+source);
        float[] c=new float[32];
        c[1]=2;c[4]=-1;c[6]=1;c[11]=-1;c[12]=what.equals("bounce")?.26f:.0002f;c[13]=(float)W/H;
        c[15]=1;c[18]=-1;c[19]=water?1:0;c[23]=32;c[27]=1;
        if(what.equals("sky")) {c[4]=0;c[5]=1;c[11]=0;c[10]=1;c[17]=1;}
        c=pack.apply(c);
        if(mode==-1) {
            // No explicit SPECTRAL_WALK flag. Native callers must get the same automatic dispatch as the UI.
            for(int i=0;i<count;i++) NativeBridge.render(0,W,H,c,1|4|32,8,0);
            NativeBridge.readLinear(FILM);
        } else {
            int volumes=what.equals("phase")?1:0;
            float[] settings={0,3,1,1,0,8,1,1,volumes,1,0,0,1,0,.012f,.5f,0,367,Math.max(0,mode),
                    .05f,.75f,.3f,0,water?3:0,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(mode==-2) {
                NativeBridge.offlineCpuSchedule(0,count); NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+45_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<count && System.nanoTime()<end) Thread.sleep(10);
                } finally {NativeBridge.offlineCpuStop();}
                for(int i=0;i<FILM.capacity();i+=8) FILM.putLong(i,0L);
                NativeBridge.offlineCpuRead(FILM,null,null,null);
            } else {
                int batch=mode<2?16:1;
                for(int i=0;i<count;i+=batch) NativeBridge.offlineRender(batch,0,0,W,H);
                NativeBridge.offlineRead(FILM,null,null,null,null);
            }
        }
        double[] rgb=new double[3];
        for(int i=0;i<N;i++) {
            float n=FILM.getFloat(16*i+12);
            if(!(n>0) || (mode<=1 && n!=count)) throw new AssertionError(label+" history "+n);
            for(int j=0;j<3;j++) rgb[j]+=FILM.getFloat(16*i+4*j)/(mode==-1?1:n)/N;
        }
        System.out.printf(Locale.ROOT,"%-19s %.6f %.6f %.6f%n",label,rgb[0],rgb[1],rgb[2]);
        return rgb;
    }
    static void match(double[] rgb,double[] expected,double scale,double error) {
        for(int i=0;i<3;i++) if(!(Math.abs(rgb[i]/scale-expected[i])<error))
            throw new AssertionError("channel "+i+" got "+rgb[i]+" expected "+scale*expected[i]);
    }
    // A black atlas texel can acquire a calibrated diffuse lobe without
    // changing the interface above it. The program is spectrally neutral,
    // so the original grey recipe is an independent RGB reference.
    static void reflectance(int m,double y) throws Exception {
        String curve="albedo=0\nreflectance=curve(lambda,360,235,.43,.43,.43)\nlights=vec3(0,0,50)\n";
        match(measure("bounce",curve+"illuminant=source.z",false,m,m<=0?384:640),WHITE,y,m==6?.082:.03);
    }
    static void standards(java.nio.file.Path packs) throws Exception {
        // Independent 0.002 nm quadrature of the original 5 nm tables
        // and the stock detector. See tests/reference/lamps.py.
        double[][] expected={
                {1.168871530,.987141592,.630114212},
                {1.185078354,.986260206,.591122470},
                {2.277748171,.721138433,-.000103436}
        };
        String[] names={"cie-led-b3","cie-fl11","cie-hp1"};
        for(int i=0;i<names.length;i++) {
            String text=java.nio.file.Files.readString(packs.resolve(names[i]+".sgi"));
            if(!text.startsWith("spectralgi 1")) throw new AssertionError("header");
            text=text.substring(text.indexOf('\n')+1);
            for(int m:new int[]{0,-2,-1}) {
                double[] rgb=measure(names[i],text,false,m,128);
                match(rgb,expected[i],6,.013);
                double luma=(.2126*rgb[0]+.7152*rgb[1]+.0722*rgb[2])/6;
                if(!(Math.abs(luma-1)<.004)) throw new AssertionError("lamp power "+luma);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            setup("lamp");
            if(args.length>0) standards(java.nio.file.Path.of(args[0]));
            for(int m:new int[]{0,-2,-1}) {
                match(measure("line",LINE+"*step(.95,-dir.y)*step(.99,normal.y)",false,m,80),GREEN,6,.006);
                match(measure("blackbody",THERMAL,false,m,80),WARM,6,.009);
                match(measure("uniform","water=vec3(.4,0,0)",true,m,80),WHITE,6*Math.exp(-.8),.008);
                match(measure("coloured",CYAN_WATER,true,m,80),CYAN,6,.008);
            }
            setup("exit");
            // Inside -> air. Radiance transmission at normal incidence includes n^2.
            for(double n:new double[]{1.12,1.5}) for(int m:new int[]{0,-1}) {
                double tr=4*n*n*n/((n+1)*(n+1));
                match(measure("index "+n,"water=0\nindex=vec3("+n+",1.2,1.28)",true,m,128),WHITE,6*tr,.01);
            }
            setup("spot");
            String medium="water=vec3(.1,.4,0)\nphase=";
            double f=measure("phase",medium+".86",true,0,256)[1];
            double b=measure("phase",medium+"-.86",true,0,256)[1];
            if(!(f>b*1.25 && b>=6*Math.exp(-1)-.015)) throw new AssertionError("directional scattering");
            setup("sky");
            String sky="sky=.25\nkey=0\n"+LINE.replace("source.z","source.y*step(.99,dir.z)")
                    +"*(1-step(.001,length(position)+length(normal)))";
            for(int m:new int[]{0,-1}) match(measure("sky",sky,false,m,96),GREEN,.25,.01);
            setup("bounce");
            // Grey surfaces under a white lamp have the same throughput at every wavelength.
            String base="albedo=.43\nlights=vec3(0,0,50)\n";
            double y=measure("bounce",base+"illuminant=source.z",false,0,384)[1];
            if(!(y>.04)) throw new AssertionError("missing lamp");
            for(int m:Boolean.getBoolean("all")?new int[]{0,-1,-2,1,2,3,4,5,7,6}:new int[]{0,-1,-2}) {
                // The lamp is above the diffuse receiver. Accept one azimuthal half
                // of the symmetric fixture. A light path must use -d, a camera path +d.
                reflectance(m,y);
                String half=LINE+"*step(.01,dir.y)*step(0,dir.x)";
                match(measure("bounce",base+half,false,m,m<=0?256:512),GREEN,.5*y,m==6?.10:.036);
                // At y=4, the lower face emits. Keep only x>0 (negative x
                // wraps to the end of the 4096-block material domain).
                // Testing the receiver or the offset shadow point instead
                // of the lamp would fail the height and normal checks.
                String site=LINE+"*step(.999,-normal.y)*step(3.99998,position.y)*(1-step(100,position.x))";
                match(measure("bounce",base+site,false,m,m<=0?256:512),GREEN,.5*y,m==6?.10:.036);
            }
            System.out.println("PASS directional light, medium, phase, index and spectral dispatch");
        } finally {NativeBridge.offlineClose();NativeBridge.close();}
    }
}
