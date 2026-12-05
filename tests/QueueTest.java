import dev.spectralgi.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;

public final class QueueTest {
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.75f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y0,float y1,float z0,float z1,int m,boolean up){
        if(up){ vertex(q,x0,y0,z0); vertex(q,x0,y1,z1); vertex(q,x1,y1,z1); vertex(q,x1,y0,z0); }
        else { vertex(q,x0,y0,z0); vertex(q,x1,y1,z0); vertex(q,x1,y1,z1); vertex(q,x0,y0,z1); }
        q.putInt(m);
    }
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            SceneSnapshot s=new SceneSnapshot();
            s.width=480; s.height=320; s.exposure=1.2f;
            s.atlasW=2; s.atlasH=1; s.atlas=buffer(8); s.atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            ByteBuffer q=buffer(500);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-1.5f,1.5f,3,3,-1.5f,1.5f,5|(24<<8),false);
            sheet(q,-.5f,.5f,1.2f,1.2f,-.5f,.5f,0,true);
            sheet(q,1.2f,2.2f,.8f,.8f,-.5f,.5f,1,true);           // a glass pane
            int quads=q.position()/100; q.flip();
            s.sections.add(new SceneSnapshot.Section(0,0,0,quads,q));
            float[] c=s.camera; c[0]=.6f;c[1]=1.6f;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.6f;c[13]=1.5f;c[15]=1;c[17]=0;c[18]=-1;c[23]=100;
            Path file=Path.of("queue","test.sgscene").toAbsolutePath();
            Files.createDirectories(file.getParent());
            s.save(file);
            RenderQueue.Job job=new RenderQueue.Job();
            job.id="queuetest"; job.scene=file; job.settings=OfflineSettings.photo(); job.settings.samples=256;
            long t0=System.nanoTime();
            RenderQueue.renderPhoto(job);
            System.out.printf("photo job rendered in %.1f s%n",(System.nanoTime()-t0)*1e-9);
            try (var files=Files.list(Path.of("spectralgi/renders/queuetest"))) { files.forEach(f -> { try { System.out.println(f.getFileName()+" "+Files.size(f)); } catch(Exception e){} }); }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
