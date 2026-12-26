package dev.spectralgi;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * One terrain worker's view of the location and timestamp tables in an
 * Anvil region. The caller owns the read-only channel and decodes each
 * chunk before requesting the next one. Never opens an external stream.
 */
final class RegionChunkReader {
    private static final int SECTOR = 4096;
    private final ByteBuffer header = ByteBuffer.allocate(2*SECTOR);
    private final ByteBuffer check = ByteBuffer.allocate(4);
    private ByteBuffer payload = ByteBuffer.allocate(8*SECTOR);

    boolean begin(FileChannel input) throws IOException {
        return read(input,header.clear(),0);
    }

    private static boolean read(FileChannel input, ByteBuffer b, long offset) throws IOException {
        while (b.hasRemaining())
            if (input.read(b,offset+b.position()) <= 0) return false;
        return true;
    }

    private boolean unchanged(FileChannel input, int offset) throws IOException {
        return read(input,check.clear(),offset) && check.getInt(0) == header.getInt(offset);
    }

    /** Returns the compression byte and exactly the declared data, or null. */
    ByteBuffer chunk(FileChannel input, int x, int z) throws IOException {
        int offset = ((x & 31) + (z & 31)*32)*4;
        int location = header.getInt(offset), sectors = location & 255;
        if (sectors == 0 || location >>> 8 < 2) return null;
        long start = (long)(location >>> 8)*SECTOR;
        // An open region can end exactly at the last compressed byte.
        // The allocation is an upper bound. Only the four-byte length,
        // format and declared payload must exist before EOF.
        long available = input.size()-start;
        if (available < 6) return null;
        int bytes = (int)Math.min(available,sectors*SECTOR);
        if (payload.capacity() < bytes) payload = ByteBuffer.allocate(sectors*SECTOR);
        if (!read(input,payload.clear().limit(bytes),start)) return null;
        int length = payload.getInt(0), id = payload.get(4) & 255;
        if (length < 2 || length > bytes-4 || id < 1 || id > 4) return null;
        // Discard concurrent relocations and saves. Live observations
        // have priority even when they contain completely empty land.
        if (!unchanged(input,offset) || !unchanged(input,offset+SECTOR)) return null;
        return payload.position(4).limit(length+4);
    }
}
