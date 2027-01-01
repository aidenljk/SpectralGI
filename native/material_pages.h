#pragma once
#include "material_address.h"
#include "material_storage.h"
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <stdexcept>
#include <vector>

namespace materialPage {

// A short-lived view over MaterialTiles. Each slab has 1024 immutable 16 x 16 pages.
struct Slabs {
    static constexpr unsigned bytes=1024*1024;
    std::vector<int> ids;
    std::vector<const unsigned char*> data;
    unsigned pages{};
    const unsigned char* page(unsigned id) const { return data[id/1024]+1024*(id%1024); }
};

// Immutable base pages. Capture can expand any prefix of whole rows without a GPU readback.
// The hash is a directory accelerator only. Compare every byte, including LabPBR alpha and unused bits.
struct Plane {
    Words words;
    unsigned shift{};
    unsigned privateStart{};
    size_t bytes() const { return 4*words.size(); }

    unsigned at(unsigned i) const { return read(words.data(),i,shift ? (shift<<2)|1u : 0,1); }
    // Live detail slots sit below the entity shelf. Split shared, filled
    // pages exactly once. Slot eviction then overwrites the private pages
    // without invalidating any other sprite, or growing the plane again.
    void own(unsigned width,unsigned height,unsigned x,unsigned y,unsigned side) {
        ownRows(width,height,x,y,side,side);
    }
    void ownRows(unsigned width,unsigned height,unsigned x,unsigned y,unsigned side,unsigned rows) {
        if ((x|y|side|rows)&15u || !side || !rows || side>width || rows>height || x>width-side || y>height-rows)
            throw std::invalid_argument("invalid detail rectangle");
        if(!shift) return;
        if (!privateStart) privateStart=unsigned(words.size());
        size_t append=0;
        for(unsigned j=y;j<y+rows;j+=16)
            for(unsigned i=x;i<x+side;i+=16)
                append+=words[(j/16)*(width/16)+i/16]<privateStart?256:0;
        if(!append) return;
        const size_t begin=words.size();
        if (begin+append>=(1u<<30)) throw std::length_error("material plane too large");
        if(words.capacity()<begin+append)
            words.reserve(begin+std::max<size_t>(append,begin/4));
        words.resize(begin+append);
        unsigned next=unsigned(begin);
        for(unsigned j=y;j<y+rows;j+=16) for(unsigned i=x;i<x+side;i+=16) {
            auto& page=words[(j/16)*(width/16)+i/16];
            if(page>=privateStart) continue;
            std::memcpy(words.data()+next,words.data()+page,1024);
            page=next;
            next+=256;
        }
    }
    void writeOwned(unsigned width,unsigned x,unsigned y,unsigned side,const unsigned char* data) {
        writeRows(width,x,y,side,side,data);
    }
    void writeRows(unsigned width,unsigned x,unsigned y,unsigned side,unsigned rows,const unsigned char* data) {
        if(!shift) {
            for(unsigned j=0;j<rows;j++)
                std::memcpy(words.data()+size_t(y+j)*width+x,data+size_t(j)*side*4,side*4);
            return;
        }
        for(unsigned j=0;j<rows;j+=16)
            for(unsigned i=0;i<side;i+=16) {
                unsigned page=words[((y+j)/16)*(width/16)+(x+i)/16];
                for(unsigned row=0;row<16;row++)
                    std::memcpy(words.data()+page+16*row,data+4*((j+row)*side+i),64);
            }
    }
    void copy(unsigned char* out,unsigned width,unsigned height) const {
        if (!shift) { std::memcpy(out,words.data(),size_t(width)*height*4); return; }
        for (unsigned y=0;y<height;++y) for (unsigned x=0;x<width;x+=16) {
            unsigned off=words[(y/16)*(width/16)+x/16]+(y%16)*16;
            std::memcpy(out+4*(size_t(y)*width+x),words.data()+off,64);
        }
    }

    // Compile directly from the sprite palette. Discard pages superseded by a partial
    // write or a graph edit. Never expand a packed plane into an intermediate atlas.
    static Plane assemble(const Slabs& src,unsigned w,unsigned h,unsigned extra,unsigned fill,bool allow) {
        const unsigned columns=(w+15)/16;
        if (!w || !h || w>32768 || h>32768 || extra>32768 || size_t(w)*(h+extra)>(1ull<<28)
                || src.ids.size()!=size_t(columns)*((h+15)/16) || !src.pages || src.pages>(1u<<22)
                || src.data.size()!=(src.pages+1023)/1024)
            throw std::invalid_argument("invalid material plane");
        for (auto ptr:src.data) if (!ptr) throw std::invalid_argument("null material slab");
        std::vector<unsigned> remap(src.pages);
        unsigned used=0;
        for (int id:src.ids) {
            if (unsigned(id)>=src.pages) throw std::invalid_argument("invalid material page");
            if (!remap[id]) remap[id]=++used;
        }
        Plane out;
        const size_t pixels=size_t(w)*(h+extra);
        const unsigned count=columns*((h+extra+15)/16);
        const unsigned overlap=extra && (h&15)?columns:0;
        const unsigned padded=(count>src.ids.size())?1:0;
        const size_t words=count+size_t(used+overlap+padded)*256;
        if (!allow || (w&(w-1)) || w<16 || pixels<65536 || words*8>=pixels*7) {
            out.words.resize(pixels);
            for (unsigned y=0;y<h;++y) for (unsigned x=0;x<w;x+=16) {
                auto row=src.page(src.ids[y/16*columns+x/16])+64*(y%16);
                std::memcpy(out.words.data()+size_t(y)*w+x,row,4*std::min(16u,w-x));
            }
            if (extra) std::fill(out.words.begin()+size_t(w)*h,out.words.end(),fill);
            return out;
        }
        while ((1u<<out.shift)<w) ++out.shift;
        out.words.initialize(words,extra>512?size_t(extra-512)*w:0);
        unsigned i=0;
        for (int id:src.ids) out.words[i++]=count+256*(remap[id]-1);
        for (unsigned id=0;id<src.pages;++id) if (remap[id])
            std::memcpy(out.words.data()+count+256*(remap[id]-1),src.page(id),1024);
        // The final block page may also be used elsewhere. Only its
        // occurrence at the block/entity boundary needs a filled tail.
        if (overlap) {
            const unsigned n=(h&15)*16;
            for (unsigned j=0;j<columns;++j) {
                auto& entry=out.words[i-columns+j];
                const unsigned offset=count+256*(used+j);
                std::copy_n(out.words.data()+entry,n,out.words.data()+offset);
                std::fill_n(out.words.data()+offset+n,256-n,fill);
                entry=offset;
            }
        }
        if (padded) {
            std::fill(out.words.begin()+i,out.words.begin()+count,count+256*(used+overlap));
            std::fill(out.words.end()-256,out.words.end(),fill);
        }
        return out;
    }

    // Source may be an unaligned direct-buffer slice. 'extra' is the live entity tail.
    static Plane build(const unsigned char* src,unsigned w,unsigned h,unsigned extra,unsigned fill,bool allow) {
        Plane out;
        const size_t pixels=size_t(w)*(h+extra);
        auto dense=[&]() {
            out.words.resize(pixels);
            std::memcpy(out.words.data(),src,size_t(w)*h*4);
            if (extra) std::fill(out.words.begin()+size_t(w)*h,out.words.end(),fill);
        };
        if (!allow || (w&(w-1)) || w<16 || pixels<65536) {
            dense();
            return out;
        }
        const unsigned columns=w/16, count=columns*((h+extra+15)/16), real=columns*((h+15)/16);
        unsigned capacity=1;
        while (capacity<2*count) capacity*=2;
        std::vector<unsigned> buckets(capacity,0), reps;
        std::vector<unsigned> table(count);
        const auto page=[&](unsigned n,unsigned* data) {
            if (n>=real) { std::fill_n(data,256,fill); return; }
            const size_t first=16*(size_t(n/columns)*w + n%columns);
            const unsigned rows=std::min(16u,h-16*(n/columns));
            for (unsigned y=0;y<rows;++y) std::memcpy(data+16*y,src+4*(first+size_t(y)*w),64);
            if (rows<16) std::fill(data+rows*16,data+256,fill);
        };
        // First pass only stores representatives. A completely unique map falls back to one dense
        // allocation without ever building a second full image or growing a multi-gigabyte vector.
        alignas(64) unsigned tile[256], other[256];
        for (unsigned n=0;n<count;++n) {
            page(n,tile);
            uint64_t hash=0x9e3779b97f4a7c15ull;
            for (unsigned i=0;i<256;i+=2) {
                uint64_t v;
                std::memcpy(&v,tile+i,8);
                hash=(hash^v)*0x100000001b3ull;
                hash^=hash>>29;
            }
            unsigned slot=unsigned(hash^(hash>>32))&(capacity-1);
            for (;;) {
                if (!buckets[slot]) {
                    reps.push_back(n);
                    buckets[slot]=unsigned(reps.size());
                    break;
                }
                page(reps[buckets[slot]-1],other);
                if (!std::memcmp(tile,other,1024)) break;
                slot=(slot+1)&(capacity-1);
            }
            table[n]=count+256*(buckets[slot]-1);
            if ((count+reps.size()*256)*8>=pixels*7) {
                dense();
                return out;
            }
        }
        while ((1u<<out.shift)<w) ++out.shift;
        out.words.initialize(count+reps.size()*256,extra>512?size_t(extra-512)*w:0);
        std::copy(table.begin(),table.end(),out.words.begin());
        for (size_t i=0;i<reps.size();++i) page(reps[i],out.words.data()+count+256*i);
        return out;
    }
};

struct Images {
    Plane spec,normal;
    unsigned layout() const {
        return (std::max(spec.shift,normal.shift)<<2) | (spec.shift?1u:0u) | (normal.shift?2u:0u);
    }
};

} // namespace materialPage
