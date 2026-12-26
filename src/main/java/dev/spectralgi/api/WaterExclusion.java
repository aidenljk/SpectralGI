package dev.spectralgi.api;

import dev.spectralgi.api.RayBatch.Vec3;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * A dry interior carried by an entity. Coordinates are local to the entity
 * section, in blocks. Each axis goes from the centre to one face. All three
 * axes must be perpendicular. This affects water interfaces only. Supply
 * the physical walls, bottom and deck separately as ordinary scene geometry.
 */
public record WaterExclusion(Vec3 center, Vec3 u, Vec3 v, Vec3 w) {
    public static final int TAG = 0x534757ff;

    public WaterExclusion {
        Objects.requireNonNull(center);
        if (!(Math.abs(center.x())<=4096 && Math.abs(center.y())<=4096 && Math.abs(center.z())<=4096))
            throw new IllegalArgumentException("Invalid water exclusion centre");
        if (!valid(u) || !valid(v) || !valid(w) || !orthogonal(u,v) || !orthogonal(u,w) || !orthogonal(v,w))
            throw new IllegalArgumentException("Expected three orthogonal half-edges between .001 and 32 blocks");
    }

    private static boolean valid(Vec3 a) {
        float m = a.dot(a);
        return m >= 1e-6f && m <= 1024;
    }

    private static boolean orthogonal(Vec3 a, Vec3 b) {
        float c = a.dot(b);
        return c*c <= 1e-5f*a.dot(a)*b.dot(b);
    }

    /** Control points transform with the other corners in a moving section. */
    public Vec3 point(int i) {
        if (i == 0) return center;
        Vec3 a = switch (i) {
            case 1 -> u;
            case 2 -> v;
            case 3 -> w;
            default -> throw new IndexOutOfBoundsException(i);
        };
        return new Vec3(center.x()+a.x(),center.y()+a.y(),center.z()+a.z());
    }

    /** Append one 100-byte record. Include it in Section.count(). */
    public void put(ByteBuffer out) {
        if (out.order() != ByteOrder.nativeOrder()) throw new IllegalArgumentException("Expected native byte order");
        if (out.remaining() < 100) throw new java.nio.BufferOverflowException();
        for (int k=0;k<4;k++) {
            Vec3 p = point(k);
            out.putFloat(p.x()).putFloat(p.y()).putFloat(p.z()).putLong(0).putInt(-1);
        }
        out.putInt(TAG);
    }
}
