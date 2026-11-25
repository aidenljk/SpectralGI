import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class ProfileProbe {
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void quad(ByteBuffer q,float[][] v,int m){ for(float[] p:v) q.putFloat(p[0]).putFloat(p[1]).putFloat(p[2]).putFloat(.75f).putFloat(.5f).putInt(-1); q.putInt(m); }
    static void box(ByteBuffer q,float x0,float y0,float z0,float x1,float y1,float z1,boolean inward,int m){
        float[][][] faces={
            {{x0,y0,z0},{x1,y0,z0},{x1,y0,z1},{x0,y0,z1}}, {{x0,y1,z0},{x0,y1,z1},{x1,y1,z1},{x1,y1,z0}},
            {{x0,y0,z0},{x0,y0,z1},{x0,y1,z1},{x0,y1,z0}}, {{x1,y0,z0},{x1,y1,z0},{x1,y1,z1},{x1,y0,z1}},
            {{x0,y0,z0},{x0,y1,z0},{x1,y1,z0},{x1,y0,z0}}, {{x0,y0,z1},{x1,y0,z1},{x1,y1,z1},{x0,y1,z1}}};
        for(float[][] f:faces){ if(inward){ quad(q,f,m);} else { quad(q,new float[][]{f[0],f[3],f[2],f[1]},m);} }
    }
    public static void main(String[] a){
        int bounces=Integer.parseInt(a[0]); int flags=Integer.parseInt(a[1]);
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8); atlas.putInt(0xff808080).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,atlas);
            ByteBuffer q=buffer(100*64);
            box(q,-8,0,-8,8,6,8,true,0);
            box(q,-2,0,-2,-1,4,-1,false,0); box(q,2,0,1,3,4,2,false,0); box(q,-4,0,3,-3,2,4,false,0);
            float[][] lamp={{-1,5.98f,-1},{1,5.98f,-1},{1,5.98f,1},{-1,5.98f,1}};
            quad(q,lamp,5|(60<<8));
            int n=q.position()/100; q.flip(); NativeBridge.section(0,0,0,q,n);
            int[] s=NativeBridge.dlss(2560,1600,3);
            if(s==null){ System.out.println("DLSS: "+NativeBridge.dlssStatus()); return; }
            float[] c=new float[32]; c[12]=.6f;c[13]=1.6f;c[15]=-1;c[17]=0;c[23]=100;
            double[] ms=new double[300];
            for(int i=0;i<600;i++){
                double t=i*0.01; c[0]=(float)(5*Math.cos(t)); c[1]=2.5f; c[2]=(float)(5*Math.sin(t));
                double fx=-Math.cos(t), fz=-Math.sin(t); c[3]=(float)fx; c[4]=-.15f; c[5]=(float)fz;
                c[6]=(float)-fz; c[7]=0; c[8]=(float)fx; c[9]=0; c[10]=-1; c[11]=0;
                double m=NativeBridge.render(0,s[0],s[1],c,flags|8,bounces,0); if(i>=300) ms[i-300]=m;
            }
            java.util.Arrays.sort(ms); System.out.printf("frame P50 %.2f ms, P95 %.2f ms%n",ms[150],ms[285]);
        } finally { NativeBridge.close(); }
    }
}
