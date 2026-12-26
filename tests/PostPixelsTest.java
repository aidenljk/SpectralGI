import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Compare nonlocal reads to an independent CPU bilinear filter and
 * verify that display paths use the immutable image, never order-dependent
 * reads of pixels still being written by another warp. */
public final class PostPixelsTest {
    static final String REVERSE="tap(vec3(1-uv.x,uv.y,0))";
    static final String SKY="key=0\nsky=vec3(.42+.39*dir.x,.22+.15*dir.y,.10)\n";
    static void require(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    static void equal(double a,double b,String message) {
        require(Math.abs(a-b)<.00006,message+" got "+a+" expected "+b);
    }
    static float[] camera(String code) {
        float[] c=new float[32];
        c[1]=2; c[5]=1; c[6]=1; c[10]=1; c[12]=.6f; c[13]=16.f/9;
        c[15]=1; c[17]=1; c[18]=16; c[23]=100; c[27]=1;
        return GraphicsProgram.compile("spectralgi 1\n"+code).apply(c);
    }
    static void sampling(int w,int h) {
        float[] src=new float[3*w*h];
        for(int i=0;i<src.length;i++) src[i]=((i*577)%1021)/1024.f;
        float[] a=src.clone();
        NativeBridge.programPost(camera("post=tap(uv+texel*vec3(-1.2,.5,0))"),a,w,h);
        for(int y=0;y<h;y++) for(int x=0;x<w;x++) for(int k=0;k<3;k++) {
            float v=0;
            for(int r=0;r<2;r++) for(int p=0;p<2;p++) {
                int i=Math.min(y+r,h-1)*w+Math.max(0,x+p-2);
                v+=src[3*i+k]*(p==0?.1f:.4f);
            }
            equal(a[(y*w+x)*3+k],v,"fractional shift");
        }
        float[] b=new float[a.length];
        NativeBridge.developImage(src,w,h,1,0,0,b,camera("post="+REVERSE));
        float[] plain=new float[a.length];
        NativeBridge.developImage(src,w,h,1,0,0,plain,camera("post=value"));
        for(int y=0;y<h;y++) for(int x=0;x<w;x++) for(int k=0;k<3;k++)
            equal(b[(y*w+x)*3+k],plain[(y*w+w-1-x)*3+k],"look");
        NativeBridge.programPost(camera("post=tap(vec3(-1e6,1e6,0))"),a,w,h);
        for(int i=0;i<a.length;i++) equal(a[i],src[3*(h-1)*w+i%3],"boundary");
    }
    static void cameraInputs() {
        int w=17,h=9;
        float[] c=camera("post=vec3(.5+.4*view_ray.y,.1+.2*underwater,.3*moonlight+.1*view_ray.z)");
        // Check the archived bytecode on the direct and developed image paths.
        for(int water=0;water<=1;water++) {
            c[19]=water; c[24]=.42f;
            float[] src=new float[w*h*3],direct=src.clone(),developed=src.clone();
            NativeBridge.programPost(c,direct,w,h);
            NativeBridge.developImage(src,w,h,1,0,0,developed,c);
            for(int y=0;y<h;y++) for(int x=0;x<w;x++) {
                double u=((2*x+1.)/w-1)*.6*16/9,v=((2*y+1.)/h-1)*.6;
                double a=1/Math.sqrt(1+u*u+v*v);
                int k=(x+y*w)*3;
                equal(direct[k],.5+.4*v*a,"camera ray");
                equal(direct[k+1],.1+.2*water,"immersion");
                equal(direct[k+2],.126+.1*a,"moon strength");
                for(int i=0;i<3;i++) equal(direct[k+i],developed[k+i],"development mismatch");
            }
        }
    }
    static int[] frame(String code,int w,int h,int[] size,int flags) {
        float[] camera=camera(SKY+"post="+code);
        for(int i=0;i<(size==null?3:20);i++)
            NativeBridge.render(0,size==null?w:size[0],size==null?h:size[1],camera,flags,3,0);
        if(size!=null) require(NativeBridge.dlssActive(),NativeBridge.dlssStatus());
        var pixels=ByteBuffer.allocateDirect(4*w*h).order(ByteOrder.nativeOrder());
        NativeBridge.readback(pixels);
        int[] result=new int[w*h];
        pixels.asIntBuffer().get(result);
        return result;
    }
    static void check(int flags,boolean dlss) {
        int w=dlss?960:128,h=w*9/16;
        int[] size=dlss?NativeBridge.dlss(w,h,2):null;
        if(dlss) require(size!=null,NativeBridge.dlssStatus());
        int[] a=frame("value",w,h,size,flags),b=frame(REVERSE,w,h,size,flags);
        double error=0,diff=0,alpha=0;
        int count=0;
        for(int y=4;y<h-4;y++) for(int x=4;x<w-4;x++) {
            int i=y*w+x,j=y*w+w-1-x;
            error+=Math.abs((b[i]&255)-(a[j]&255));
            diff+=Math.abs((b[i]&255)-(a[i]&255));
            alpha+=Math.abs((b[i]>>>24)-(a[i]>>>24));
            count++;
        }
        System.out.printf(Locale.ROOT,"flags %d DLSS %b red change %.4f mirror MAE %.4f alpha %.4f%n",
                flags,dlss,diff/count,error/count,alpha/count);
        require(diff/count>22 && error/count<3 && alpha/count<1,"nonlocal post did not mirror");
        int[] sensor=frame(".4+.25*view_ray+.1*(underwater+moonlight)",w,h,size,flags);
        int[] expected=frame(".4+.25*normalize(vec3((2*uv.x-1)*1.066666667,(2*uv.y-1)*.6,1))",w,h,size,flags);
        double mae=0;
        for(int i=0;i<sensor.length;i++) for(int shift=0;shift<24;shift+=8)
            mae+=Math.abs((sensor[i]>>shift&255)-(expected[i]>>shift&255));
        mae/=3.*sensor.length;
        System.out.printf(Locale.ROOT,"view ray MAE %.6f%n",mae);
        require(mae<1,"wrong post camera basis, pixel orientation or immersion");
    }
    static void reject(Runnable attempt) {
        try { attempt.run(); }
        catch (RuntimeException expected) { return; }
        throw new AssertionError("Accepted invalid reconstruction read");
    }
    static void reconstruction(int flags,boolean dlss) {
        int w=dlss?960:128,h=w*9/16,n=w*h;
        int[] size=dlss?NativeBridge.dlss(w,h,2):new int[]{w,h};
        require(size!=null,NativeBridge.dlssStatus());
        float[] c=camera(SKY+"post=0");
        c[27]=3.5f;
        for(int i=0;i<(dlss?24:4);i++) NativeBridge.render(0,size[0],size[1],c,flags,3,0);
        var out=ByteBuffer.allocateDirect(n*12+6).order(ByteOrder.nativeOrder());
        out.put(0,(byte)33).put(1+12*n,(byte)91);
        out.position(1).limit(1+12*n);
        NativeBridge.readReconstructed(out,w,h);
        require(out.position()==1 && out.limit()==1+12*n,"changed cursor");
        var rgb=out.asFloatBuffer();
        double error=0;
        for(int i=0;i<n;i++) {
            float r=rgb.get(i*3),g=rgb.get(i*3+1),b=rgb.get(i*3+2);
            require(Float.isFinite(r+g+b),"invalid HDR colour");
            error+=Math.abs(r-.42)+Math.abs(g-.22)+Math.abs(b-.10);
        }
        int low=3*((h/4)*w+w/2),high=3*((3*h/4)*w+w/2);
        int left=3*((h/2)*w+w/4),right=left+3*w/2;
        System.out.printf(Locale.ROOT,"HDR flags=%d dlss=%s green %.4f to %.4f red %.4f to %.4f blue %.5f%n",
                flags,dlss,rgb.get(low+1),rgb.get(high+1),rgb.get(left),rgb.get(right),rgb.get(high+2));
        require(error/n<.31 && rgb.get(high+1)-rgb.get(low+1)>.045 && rgb.get(right)-rgb.get(left)>.17,
                "wrong row order, exposure or grading");
        require(Math.abs(rgb.get(high+2)-.10f)<.02f,"blue reconstruction gain");
        if((flags&8)==0) {
            var raw=ByteBuffer.allocateDirect(n*16).order(ByteOrder.nativeOrder());
            NativeBridge.readLinear(raw);
            for(int i=0;i<n;i++) for(int j=0;j<3;j++)
                require(raw.getFloat(16*i+j*4)==rgb.get(3*i+j),"unfiltered reconstruction");
        }
        reject(()->NativeBridge.readReconstructed(out.asReadOnlyBuffer(),w,h));
        reject(()->NativeBridge.readReconstructed(out,w-1,h));
        reject(()->NativeBridge.readReconstructed(out.duplicate().position(2),w,h));
        out.clear();
        require(out.get(0)==33 && out.get(1+12*n)==91,"overwrote neighbouring pixels");
        if(dlss) {
            NativeBridge.dlss(0,0,2);
            reject(()->NativeBridge.readReconstructed(out,w,h));
        }
        NativeBridge.reset();
        reject(()->NativeBridge.readReconstructed(out,w,h));
    }
    static void signedFilm() throws ReflectiveOperationException {
        var display=Class.forName("dev.spectralgi.RenderQueue").getDeclaredMethod("displayLinear",
                float[].class,int.class,int.class,float.class,boolean.class,float[].class);
        display.setAccessible(true);
        // The total luminance is above the night threshold and below
        // bloom. A mirrored tap has to see the *other* negative value.
        float[] src={.88f,-.1f,.3f, 1.3f,-.15f,.4f};
        float[] pack=camera("sensor=vec3(.25,0,0)\npost=vec3(-value.y,-"+REVERSE+".y,value.z)");
        for(boolean look:new boolean[]{false,true}) {
            float[] out=(float[])display.invoke(null,src,2,1,1.2f,look,pack);
            float[] expected={.12f,.18f,.36f, .18f,.12f,.48f};
            for(int i=0;i<6;i++) equal(out[i],expected[i],"signed film look="+look+" channel="+i);
            float[] plain=(float[])display.invoke(null,src,2,1,1.2f,look,camera("key=0"));
            equal(plain[1],0,"ungraded film");
        }
        float[] out=new float[6];
        NativeBridge.developImage(src,2,1,1,0,0,out,pack);
        equal(out[0],.1,"native point");
        equal(out[1],.15,"native tap");
        equal(src[1],-.1,"source mutated");
    }
    public static void main(String[] args) throws ReflectiveOperationException {
        for(String bad:new String[]{"sky=tap(dir)","tag=texel","albedo=tap(uv)","post=tap()","roughness=texel.x",
                                    "albedo=underwater","sky=view_ray","proposal=moonlight","sky=water_path","post=water_path(2)"}) {
            try { camera(bad); throw new AssertionError(bad); }
            catch(IllegalArgumentException expected) { /* invalid outside post */ }
        }
        NativeBridge.load();
        try {
            signedFilm();
            cameraInputs();
            sampling(1,1); sampling(127,19); sampling(2,41);
            NativeBridge.reset();
            NativeBridge.atlas(1,1,ByteBuffer.allocateDirect(4).putInt(0,-1));
            NativeBridge.look(0,0);
            for(int f:new int[]{1,33,9}) check(f,false);
            for(int f:new int[]{1,33,9}) reconstruction(f,false);
            if(!Boolean.getBoolean("skipDlss")) {
                check(9,true);
                reconstruction(9,true);
            }
            System.out.println("PASS immutable stencils, subpixel filtering, borders, raw, reference, denoised and DLSS");
        } finally { NativeBridge.close(); }
    }
}
