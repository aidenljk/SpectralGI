package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

/**
 * An in-game recording has one dynamic entity section. In a headless
 * preview there is no vanilla pass to draw it. Make it camera-visible
 * and retain the previous corners only while its layout is stable.
 */
final class ReplayGeometry implements Consumer<SceneSnapshot.Section> {
    private static final class Pose {
        int x,y,z,count;
        ByteBuffer corners;
        long layout;

        void load(SceneSnapshot.Section section,int liveY) {
            x=section.x(); y=liveY; z=section.z(); count=section.count();
            int bytes=count*48;
            if (corners==null || corners.capacity()<bytes)
                corners=ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
            corners.clear();
            ByteBuffer quads=section.quads().duplicate().order(ByteOrder.nativeOrder());
            long code=1;
            for (int i=0;i<count;i++) {
                for (int k=0;k<4;k++) {
                    int off=i*100+k*24;
                    corners.putLong(quads.getLong(off)).putInt(quads.getInt(off+8));
                    // UVs and material reveal a changed model, entity
                    // order or new atlas. Never infer motion from colour.
                    code=31*code+quads.getInt(off+12);
                    code=31*code+quads.getInt(off+16);
                }
                code=31*code+quads.getInt(i*100+96);
            }
            corners.flip();
            layout=code;
        }

        boolean follows(Pose before) {
            return count!=0 && x==before.x && y==before.y && z==before.z &&
                    count==before.count && layout==before.layout;
        }
    }

    static int liveY(int y) {
        if (FrameStream.entityKey(y))
            return y+SceneSnapshot.TRACED_KEY_Y-SceneSnapshot.ENTITY_KEY_Y;
        return y;
    }

    static void upload(SceneSnapshot.Section s) {
        NativeBridge.section(s.x(),liveY(s.y()),s.z(),s.quads(),s.count());
    }

    private Pose before=new Pose(), current=new Pose();
    private boolean changed,motion;

    @Override public void accept(SceneSnapshot.Section s) {
        upload(s);
        int y=liveY(s.y());
        if (y<3*SceneSnapshot.ENTITY_KEY_Y/2) return;
        if (s.count()==0) {
            Pose active=changed?current:before;
            if (active.x==s.x() && active.y==y && active.z==s.z()) {
                current.count=0;
                changed=true;
            }
        } else {
            // FrameStream's section storage is recycled after this callback.
            current.load(s,y);
            changed=true;
        }
    }

    // The origin has now been selected for the current output frame.
    void advance() {
        if (!changed) return;
        motion=current.follows(before);
        if (current.count>0) NativeBridge.sectionPrevious(current.x,current.y,current.z,
                motion?before.corners:null,motion?current.count:0);
        Pose tmp=before; before=current; current=tmp;
        changed=false;
    }

    // A second pass at the same instant has no object displacement. Also
    // covers output times between consecutive recorded mesh changes.
    void settle() {
        if (!motion) return;
        NativeBridge.sectionPrevious(before.x,before.y,before.z,null,0);
        motion=false;
    }
}
