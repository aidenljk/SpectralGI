package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** Only the temporary synthetic region is writable. The reader never owns a writer. */
public final class RegionChunkReaderTest {
    private static final int SIZE = 4096, X = -15, Z = 60, AT = 4*(17+28*32);

    private static void check(boolean value) {
        if (!value) throw new AssertionError("Unexpected region payload");
    }

    private static void write(FileChannel file, int at, int value) throws Exception {
        ByteBuffer data = ByteBuffer.allocate(4).putInt(0,value);
        while (data.hasRemaining()) file.write(data,at+data.position());
    }

    public static void main(String[] args) throws Exception {
        var path = Files.createTempFile("spectralgi-tail-", ".mca");
        try (var writer=FileChannel.open(path,StandardOpenOption.WRITE);
             var input=FileChannel.open(path,StandardOpenOption.READ)) {
            RegionChunkReader reader = new RegionChunkReader();
            check(!reader.begin(input));
            int start=2*SIZE, sectors=12, location=(2<<8)|sectors;
            write(writer,AT,location);
            write(writer,AT+SIZE,153);
            // Vary terminal padding, crossing several sector boundaries.
            for (int tail:new int[]{0,1,2274,2898,3903,4095}) {
                int length=sectors*SIZE-tail-4;
                byte[] frame=new byte[length+4];
                Arrays.fill(frame,(byte)0x5a);
                ByteBuffer data=ByteBuffer.wrap(frame).putInt(0,length).put(4,(byte)2);
                while(data.hasRemaining()) writer.write(data,start+data.position());
                writer.truncate(start+frame.length);
                check(reader.begin(input));
                check(reader.chunk(input,X+1,Z)==null);
                ByteBuffer got=reader.chunk(input,X,Z);
                check(got!=null && got.remaining()==length && got.get()==2);
                while(got.hasRemaining()) check(got.get()==(byte)0x5a);
                // The old contents of the reused buffer must not complete
                // the shorter file. Never consume a following sector.
                writer.truncate(start+frame.length-1);
                check(reader.chunk(input,X,Z)==null);
            }
            write(writer,start+sectors*SIZE+4,0x12345678);
            write(writer,start,sectors*SIZE-3);
            check(reader.chunk(input,X,Z)==null);
            for(int length:new int[]{Integer.MIN_VALUE,-1,0,1,Integer.MAX_VALUE}) {
                write(writer,start,length);
                check(reader.chunk(input,X,Z)==null);
            }
            write(writer,start,2);
            for(int format:new int[]{0,1,2,3,4,5,130,255}) {
                write(writer,start+4,format<<24|0x123456);
                ByteBuffer p=reader.chunk(input,X,Z);
                if(format>=1 && format<=4) check(p!=null && p.remaining()==2 && p.get()==format && p.get()==0x12);
                else check(p==null);
            }
            write(writer,start+4,2<<24|0x123456);
            check(reader.chunk(input,X,Z)!=null);
            write(writer,AT+SIZE,154);
            check(reader.chunk(input,X,Z)==null);
            check(reader.begin(input) && reader.chunk(input,X,Z)!=null);
            write(writer,AT,location+1);
            check(reader.chunk(input,X,Z)==null);
            for(int invalid:new int[]{1,257,512,0x7fffff01,0xffffff01}) {
                write(writer,AT,invalid);
                check(reader.begin(input) && reader.chunk(input,X,Z)==null);
            }
            check(input.position()==0);
        } finally {
            Files.deleteIfExists(path);
        }
        System.out.println("PASS open region tail, stale bytes, truncation, format and ownership");
    }
}
