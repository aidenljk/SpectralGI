package dev.spectralgi;

import java.nio.ByteBuffer;

/** A bit for each block touched by a promoted cutout, only for
 * sections containing such faces. Updated with the actual bound UVs.
 * This describes places where the two alpha masks can disagree. */
final class DetailMask {
    static final int WORDS = 4096 / 32;

    private static int span(ByteBuffer vertices, int offset) {
        float a=vertices.getFloat(offset), b=vertices.getFloat(offset+24);
        float c=vertices.getFloat(offset+48), d=vertices.getFloat(offset+72);
        float lo=Math.min(Math.min(a,b), Math.min(c,d));
        float hi=Math.max(Math.max(a,b), Math.max(c,d));
        // An axis-aligned face on a cell boundary can reconstruct on either
        // side. Do not bleed a full cube sideways into neighbouring columns.
        if (!(hi>=0 && lo<=16 && hi-lo<=4)) return -1;
        int first=(int)Math.floor(lo), last=(int)Math.ceil(hi)-1;
        if (hi-lo<.0002f) {
            first=(int)Math.floor(lo-.0002f);
            last=(int)Math.floor(hi+.0002f);
        }
        return Math.max(first,0) | Math.min(last,15)<<8;
    }

    static int[] mark(int[] cells,ByteBuffer vertices,int offset) {
        int x=span(vertices,offset), y=span(vertices,offset+4), z=span(vertices,offset+8);
        if ((x | y | z)<0) return cells;
        if (cells==null) cells=new int[WORDS];
        for(int k=z&255;k<=z>>8;k++) for(int j=y&255;j<=y>>8;j++) {
            int lo=(x&255) + 16*j + 256*k;
            int mask=(2<<((x>>8)-(x&255)))-1;
            cells[lo>>5]|=mask<<(lo&31); // a 16-wide row never crosses a word
        }
        return cells;
    }
}
