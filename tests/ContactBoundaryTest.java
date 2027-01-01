package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** A neighbour can leave our transmitted medium unchanged even when its mesh is completely new.
 * Compare the invalidation decision to what the GPU and the recording would actually receive. */
public final class ContactBoundaryTest {
    private static final int STRIDE = TerrainCodec.QUAD_BYTES;

    private static ByteBuffer face(int side, float offset, float low, int word) {
        int a = side >> 1;
        var b = ByteBuffer.allocate(STRIDE).order(ByteOrder.nativeOrder());
        for (int v = 0; v < 4; ++v) {
            int p = v * 24;
            b.putFloat(p + 4 * a, 16 * (side & 1) + offset);
            b.putFloat(p + 4 * ((a+1)%3), low + (v == 1 || v == 2 ? 1 : 0));
            b.putFloat(p + 4 * ((a+2)%3), 8 + v / 2);
            b.put(p + 23, (byte)255);
        }
        return b.putInt(96,word);
    }

    private static Contacts.Index index(ByteBuffer... quads) {
        var index = new Contacts.Index();
        for (int i = 0; i < quads.length; ++i) Contacts.add(index, quads[i], 1, i * STRIDE);
        return index;
    }

    private static byte[] mark(int side, Contacts.Index own, Contacts.Index other, ByteBuffer[] quads) {
        ByteBuffer upload = ByteBuffer.allocate(STRIDE * quads.length);
        for (var q : quads) upload.put(q.duplicate());
        var around = new Contacts.Index[6];
        around[side] = other;
        Contacts.mark(upload.flip(), own, around);
        return upload.array();
    }

    private static void check(int side, boolean expected, Contacts.Index before, Contacts.Index after, ByteBuffer... own) {
        Contacts.Index faces = index(own);
        boolean actual = !Arrays.equals(mark(side,faces,before,own), mark(side,faces,after,own));
        if (actual != expected || faces.changesAcross(side,before,after) != actual
                || faces.changesAcross(side,after,before) != actual)
            throw new AssertionError("side " + side + " expected " + expected + " actual " + actual);
    }

    public static void main(String[] args) {
        for (int s = 0; s < 6; ++s) {
            int n = s ^ 1;
            ByteBuffer glass = face(s,0,8,1);
            Contacts.Index water = index(face(n,0,8,0x11339903));
            Contacts.Index ice = index(face(n,0,8,6));
            check(s,true,null,water,glass);
            check(s,true,water,ice,glass);
            check(s,false,water,index(face(n,0,8,0x11339903), face(n,0,4,1)),glass);
            check(s,false,ice,index(face(n,0,8,0x44556606)),glass);
            check(s,false,null,index(face(n,0,8,1)),glass);
            check(s,false,null,index(face(n,0,8.05f,3)),glass);
            check(s,true,water,index(face(n,0,8,0x11339803)),glass);
            check(s,false,null,water,glass,face(s,0,8,6)); // A local partner wins.
            check(s,true,null,index(face(n,0,8,0x183302)),face(s,0,8,0x113302));
            float d = (s & 1) == 0 ? 1 : -1;
            check(s,true,null,index(face(n,d*.00014f,8,3)),face(s,d*.00008f,8,1));
            check(s,false,null,index(face(n,d*.00025f,8,3)),face(s,d*.00008f,8,1));
            check(s,false,null,water,face(s,d*.00011f,8,1));
            if (!index(face(s,d*.04f,8,5)).samplesFluid(s)
                    || index(face(s,d*.2f,8,5)).samplesFluid(s) || water.samplesFluid(n))
                throw new AssertionError("emitter fluid sample " + s);
        }
        System.out.println("PASS Six section sides agree with packed medium words, including tolerances and edits.");
    }
}
