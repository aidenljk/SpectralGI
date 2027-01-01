package dev.spectralgi;

import java.nio.*;

/** Test replacement on the GPU, including a PBR-only change while the
 * colour bytes, coordinates and GAS all stay fixed. */
public final class LiveDetailTest {
    static final int W=2048, H=1024, Y=H+512, S=96;
    static final ByteBuffer linear=memory(S*S*16);
    static final ByteBuffer tile=memory(12*1024*1024);
    static ByteBuffer memory(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }
    static void fill(ByteBuffer plane,int at,int count,int texel) {
        for(int i=0;i<count;i++) plane.putInt(4*(at+i),texel);
    }
    static void patch(int x,int side,int colour,int spec,int normal) {
        int n=side*side;
        fill(tile,0,n,colour);
        fill(tile,n,n,spec);
        fill(tile,2*n,n,normal);
        NativeBridge.uploadDetail(x,Y,side,tile);
    }
    static void sheet(int x,int side) {
        var q=memory(100);
        for(int i=0;i<4;i++) {
            float u=i>=2?1:0,v=(i==1||i==2)?1:0;
            q.putFloat(2*u).putFloat(0).putFloat(2*v)
                    .putFloat((x+side*u)/W).putFloat((Y+side*v)/H).putInt(-1);
        }
        q.putInt(0);
        NativeBridge.section(0,0,0,q.flip(),1);
    }
    static double[] sample() {
        float[] c=new float[32];
        c[0]=c[2]=1;c[1]=2;c[4]=-1;c[6]=1;c[11]=-1;
        c[12]=.35f;c[13]=1;c[15]=.8f;c[16]=.6f;c[17]=1;c[18]=-1;c[23]=100;c[27]=1;
        for(int i=0;i<4;++i) NativeBridge.render(0,S,S,c,33,3,0);
        NativeBridge.readLinear(linear);
        double[] rgb=new double[3];
        for(int i=0;i<S*S;++i) for(int k=0;k<3;++k) rgb[k]+=linear.getFloat(i*16+4*k)/(S*S);
        System.out.println(java.util.Arrays.toString(rgb));
        return rgb;
    }
    static void check(boolean value) { if(!value) throw new AssertionError(); }
    static void reject(Runnable operation) {
        try { operation.run(); }
        catch(IllegalStateException expected) { return; }
        throw new AssertionError("Detail request should have been rejected");
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            int n=W*H;
            var a=memory(4*n);var s=memory(4*n);var b=memory(4*n);
            fill(a,0,n,0xffff4040);fill(s,0,n,0x00000a28);fill(b,0,n,0xffff8080);
            NativeBridge.atlasReserved(W,H,1536,a);
            NativeBridge.pbrAtlas(W,H,s,b);
            NativeBridge.reset();
            reject(()->NativeBridge.uploadDetail(0,H,512,tile));
            reject(()->NativeBridge.uploadDetail(0,Y,128,tile));
            reject(()->NativeBridge.uploadDetail(1040,Y,1024,tile));
            reject(()->NativeBridge.uploadDetail(0,Y,512,memory(4*512*512)));
            reject(()->NativeBridge.uploadDetailRows(0,Y,1024,tile,1,128));
            reject(()->NativeBridge.uploadDetailRows(0,Y,1024,tile,960,128));
            reject(()->NativeBridge.uploadDetailRows(0,Y,1024,tile,0,0));
            reject(()->NativeBridge.uploadDetailRows(0,Y,1024,tile,-64,128));
            patch(0,1024,0xff2020da,0x00000a28,0xffff8080);
            sheet(0,1024);
            var red=sample();
            check(red[0]>6*red[1] && red[0]>6*red[2]);
            // A base sprite can animate on the same tick as a PBR-only
            // slot refresh. Exercise both orderings and a padded frame.
            var strip=memory(4*(64*71-7));
            fill(strip,0,strip.capacity()/4,0xff2060da);
            NativeBridge.atlasFrame(0,0,64,64,71,strip);
            patch(0,1024,0xff2020da,0x00000a28,0xff308080);
            var ao=sample();
            check(ao[0]<.4*red[0] && ao[0]>.10*red[0]);
            patch(0,1024,0xff2020da,0x0080f0fa,0xffff8080);
            fill(strip,0,strip.capacity()/4,0xff1860a0);
            NativeBridge.atlasFrame(0,0,64,64,71,strip);
            var metal=sample();
            check(Math.abs(metal[0]/red[0]-1)>.05);
            fill(strip,0,strip.capacity()/4,0xffe09920);
            NativeBridge.atlasFrame(0,0,64,64,71,strip);
            var animated=sample();
            check(Math.abs(animated[0]/metal[0]-1)<.06);
            fill(tile,0,512*512,0xff20da20);
            fill(tile,512*512,512*512,0x00000a28);
            fill(tile,2*512*512,512*512,0xffff8080);
            for(int row=0;row<512;row+=128) {
                NativeBridge.uploadDetailRows(1024,Y,512,tile,row,128);
                var active=sample();
                check(Math.abs(active[0]/metal[0]-1)<.06);
            }
            sheet(1024,512);
            var green=sample();
            check(green[1]>6*green[0] && green[1]>6*green[2]);
            patch(1536,256,0xffda2020,0x00000a28,0xffff8080);
            sheet(1536,256);
            var blue=sample();
            check(blue[2]>6*blue[0] && blue[2]>6*blue[1]);
            sheet(1024,512);
            patch(0,1024,0xff2020da,0x00000a28,0xffff8080);
            var other=sample();
            check(Math.abs(other[1]/green[1]-1)<.06);
            sheet(0,1024);
            var back=sample();
            check(Math.abs(back[0]/red[0]-1)<.06);
            int rows=Y+1024;
            var spec=memory(4*W*rows);var normal=memory(4*W*rows);
            NativeBridge.copyPbr(W,rows,spec,normal);
            for(int i=0;i<W*rows;++i) {
                check(spec.getInt(4*i)==0x00000a28);
                check(normal.getInt(4*i)==0xffff8080);
            }
        } finally { NativeBridge.close(); }
        System.out.println("PASS live detail, both PBR-only edits, neighbour isolation, base and entity planes");
    }
}
