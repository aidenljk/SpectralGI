import dev.spectralgi.RecordingWriter;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.HullTrack;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;

/**
 * Headless cinema example. Input is the "wake" photo of shots-ripples.txt
 * with one +Z-facing boat and no other entities. The model, textures, sun
 * and terrain all come from the supplied capture. No Minecraft classes.
 */
public final class WakeDirector {
    private static final double CRUISE = 3.5, BRAKE = 1.4, STOP = CRUISE + BRAKE;
    private static final float LENGTH = 6.3f;
    private static final double RADIUS = 10.5, SPEED = 4.2;
    private record Pose(double x, double z, double dx, double dz, double speed) {}
    private final SceneSnapshot scene;
    private final SceneSnapshot.Section boat;
    private final ByteBuffer original, moving;
    private final double startX, startZ;
    private final float surface;

    WakeDirector(SceneSnapshot base) {
        scene = base;
        HullTrack track = Environment.from(base.camera).hull();
        if (track == null) throw new IllegalArgumentException("Capture a moving boat with interaction waves enabled");
        surface = track.level();
        float[] p = track.positions();
        startX = base.originX+p[p.length-2];
        startZ = base.originZ+p[p.length-1];
        boat = base.sections.stream().filter(s -> s.y() >= SceneSnapshot.ENTITY_KEY_Y/2).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No captured boat"));
        original = boat.quads().duplicate().order(ByteOrder.nativeOrder());
        moving = ByteBuffer.allocateDirect(boat.count()*100).order(ByteOrder.nativeOrder());
        moving.put(original.duplicate().position(0)).flip();
        for (int i = 0; i < boat.count(); ++i) for (int v = 0; v < 4; ++v) {
            int j = 100*i + 24*v;
            if (Math.abs(boat.x()*16.+original.getFloat(j)-startX)>1.8 ||
                    Math.abs(boat.z()*16.+original.getFloat(j+8)-startZ)>1.8 ||
                    Math.abs((boat.y()-SceneSnapshot.ENTITY_KEY_Y)*16.+original.getFloat(j+4)-surface)>1.4)
                throw new IllegalArgumentException("Expected a single, isolated boat");
        }
    }

    // A circular arc in the open lake, then a smooth stop. Integrating
    // speed analytically keeps the pressure history independent of FPS.
    private Pose pose(double t) {
        double u = Math.clamp((t-CRUISE)/BRAKE,0,1);
        double distance = SPEED*(Math.min(t,CRUISE)+BRAKE*(u-u*u*u+.5*u*u*u*u));
        double a = -.34+distance/RADIUS;
        double dx = Math.sin(a), dz = Math.cos(a);
        return new Pose(startX+RADIUS*(1-dz), startZ-2.6+RADIUS*dx,
                dx,dz,SPEED*(1-u*u*(3-2*u)));
    }

    private HullTrack history(double time, float strength) {
        double last = Math.min(time,STOP);
        float[] path = new float[2*HullTrack.MAX_POINTS];
        for (int i=0;i<HullTrack.MAX_POINTS;i++) {
            Pose p = pose(last-.30*(HullTrack.MAX_POINTS-1-i));
            path[2*i] = (float)(p.x-scene.originX);
            path[2*i+1] = (float)(p.z-scene.originZ);
        }
        return new HullTrack(surface,(float)(time-last),.30f,strength,path);
    }

    private SceneSnapshot.Section mesh(Pose p) {
        // Packed section coordinates are relative to that section's
        // origin. Keep the key stable so each frame replaces its mesh.
        double ox=boat.x()*16., oz=boat.z()*16., oy=(boat.y()-SceneSnapshot.ENTITY_KEY_Y)*16.;
        double bank=.25*Math.atan(p.speed*p.speed/(9.80665*RADIUS));
        double c=Math.cos(bank),s=Math.sin(bank);
        for(int i=0;i<boat.count();i++) for(int v=0;v<4;v++) {
            int j=100*i+24*v;
            double x=ox+original.getFloat(j)-startX, y=oy+original.getFloat(j+4)-surface;
            double z=oz+original.getFloat(j+8)-startZ, a=c*x-s*y;
            moving.putFloat(j,(float)(p.x-ox+p.dz*a+p.dx*z));
            moving.putFloat(j+4,(float)(surface-oy+s*x+c*y));
            moving.putFloat(j+8,(float)(p.z-oz-p.dx*a+p.dz*z));
        }
        return new SceneSnapshot.Section(boat.x(),boat.y(),boat.z(),boat.count(),moving);
    }

    private float[] camera(float seconds,Pose p,float strength) {
        var env=Environment.from(scene.camera).clearImpacts().clearHull()
                .wind(.4f,1.8f).waves(true,.16f).waveSpectrum(true).whitecaps(1).waterGeometry(2)
                .cloudTravel(1.8f*(scene.camera[18]+seconds));
        if (strength>0) env.hull(history(seconds,strength));
        float[] c=env.snapshot();
        c[18]+=seconds;
        double eyeX=startX-5.9,eyeZ=startZ+1.8,eyeY=surface+6.5;
        double x=p.x-eyeX-1.2*p.dx,z=p.z-eyeZ-1.2*p.dz;
        double d=Math.hypot(x,z), r=Math.hypot(d,eyeY-surface);
        double co=x/d,si=z/d,down=(eyeY-surface)/r,flat=d/r;
        c[0]=(float)(eyeX-scene.originX);c[1]=(float)eyeY;c[2]=(float)(eyeZ-scene.originZ);
        c[3]=(float)(flat*co); c[4]=(float)-down; c[5]=(float)(flat*si);
        c[6]=(float)-si; c[7]=0; c[8]=(float)co;
        c[9]=(float)(down*co); c[10]=(float)flat; c[11]=(float)(down*si);
        c[12]=(float)(4.25/r); c[19]=0;
        return c;
    }

    void write(Path dest,int fps,float strength) throws Exception {
        if (fps<1 || fps>240 || !(strength>=0 && strength<=3)) throw new IllegalArgumentException("Invalid FPS or gain");
        int n=Math.round(LENGTH*fps);
        try(var out=RecordingWriter.create(dest,scene)) {
            for(int i=0;i<=n;i++) {
                float seconds=(float)i/fps;
                Pose p=pose(seconds);
                out.frame(seconds,camera(seconds,p,strength),scene.originX,scene.originZ,
                        scene.exposure,List.of(mesh(p)));
            }
            System.out.println((n+1)+" frames in "+out.finish());
        }
    }

    public static void main(String[] args) throws Exception {
        if(args.length<2 || args.length>4)
            throw new IllegalArgumentException("WakeDirector wake.sgscene new-directory [fps] [pressure-gain]");
        new WakeDirector(SceneSnapshot.load(Path.of(args[0]))).write(Path.of(args[1]),
                args.length>2?Integer.parseInt(args[2]):30,args.length>3?Float.parseFloat(args[3]):1);
    }
}
