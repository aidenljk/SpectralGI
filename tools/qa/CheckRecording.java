package dev.spectralgi;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;

/** Audit texture-promotion churn across a Cinema shot, without loading a GPU.
 * Reports terrain changes separately from entities. An optional x,y,z argument
 * requires a real edit of that section. Use "-" for stationary geometry. */
public final class CheckRecording {
    private record Entry(int count,byte[] full,byte[] withoutUv) {}
    private final HashMap<String,Entry> hashes=new HashMap<>();
    private final byte[] page=new byte[100*512];
    private int uvOnly;
    private static final boolean DETAILS=Boolean.getBoolean("detailDeltas");
    private final HashSet<String> changed=new HashSet<>();
    private final MessageDigest digest;
    private long duplicateBytes, realBytes;
    private int duplicates, updates, entities;

    private CheckRecording() throws NoSuchAlgorithmException {
        digest=MessageDigest.getInstance("SHA-256");
    }

    private byte[] exceptUv(ByteBuffer faces,int bytes) {
        for(int from=0;from<bytes;from+=page.length) {
            int n=Math.min(page.length,bytes-from);
            faces.get(from,page,0,n);
            for(int i=0;i<n;i+=100) for(int v=12;v<96;v+=24)
                Arrays.fill(page,i+v,i+v+8,(byte)0);
            digest.update(page,0,n);
        }
        return digest.digest();
    }

    private void visit(SceneSnapshot.Section section,boolean initial) {
        if(FrameStream.entityKey(section.y())) {
            if(!initial) ++entities;
            return;
        }
        String key=section.x()+","+section.y()+","+section.z();
        int bytes=section.count()*100;
        ByteBuffer buffer=section.quads();
        if(bytes>0) digest.update(buffer.duplicate().position(0).limit(bytes));
        byte[] value=digest.digest();
        Entry old=hashes.get(key);
        if(!initial && old!=null && Arrays.equals(value,old.full)) {
            if(DETAILS) System.out.printf("section %s duplicate of %d faces%n",key,section.count());
            ++duplicates;
            duplicateBytes+=bytes;
            return;
        }
        Entry now=new Entry(section.count(),value,exceptUv(buffer,bytes));
        hashes.put(key,now);
        if(initial) return;
        boolean rebound=old!=null && Arrays.equals(old.withoutUv,now.withoutUv);
        if(rebound) ++uvOnly;
        if(DETAILS) System.out.printf("section %s %s -> %d %s%n",key,
                old==null?"absent":Integer.toString(old.count),now.count,
                rebound?"UV only":old==null?"inserted":now.count==0?"removed":"content");
        realBytes+=bytes;
        ++updates;
        changed.add(key);
    }

    private void check(Path dir,String required) throws IOException {
        SceneSnapshot scene=SceneSnapshot.load(dir.resolve("base.sgscene"));
        for(var s:scene.sections) visit(s,true);
        int groups=0;
        double length=0, x=0,z=0;
        try(var frames=new FrameStream(dir,SceneEdits.CameraEdit.IDENTITY)) {
            FrameStream.Preview next;
            while((next=frames.preview())!=null) {
                var frame=frames.advanceTo(next.time(),s->visit(s,false));
                double px=frame.originX()+frame.camera()[0],pz=frame.originZ()+frame.camera()[2];
                if(groups>0) length+=Math.hypot(px-x,pz-z);
                x=px;
                z=pz;
                ++groups;
            }
        }
        System.out.printf(java.util.Locale.ROOT,
                "%s base=%d atlas=%dx%d frames=%d motion=%.3f entityUpdates=%d changes=%d bytes=%d duplicates=%d repeatedBytes=%d affected=%d%n",
                dir.getFileName(),scene.sections.size(),scene.atlasW,scene.atlasH,groups,length,
                entities,updates,realBytes,duplicates,duplicateBytes,changed.size());
        if(changed.size()<=12) System.out.println("Changed "+changed);
        System.out.println("UV-only changes "+uvOnly);
        if(groups==0) throw new AssertionError("empty recording");
        if(required==null) return;
        if(uvOnly!=0) throw new AssertionError("UV-only recording churn "+uvOnly);
        if("-".equals(required)) {
            if(updates!=0) throw new AssertionError("unexpected terrain edits "+changed);
        } else if(!changed.contains(required)) throw new AssertionError("missing edit "+required);
    }

    public static void main(String[] args) throws Exception {
        if(args.length<1 || args.length>2) throw new IllegalArgumentException("recording [edit x,y,z or -]");
        new CheckRecording().check(Path.of(args[0]),args.length==2?args[1]:null);
    }
}
