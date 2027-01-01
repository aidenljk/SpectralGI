#pragma once
#include "shared.h"
#include "material_pages.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <vector>

// Keep every texel reachable by the current geometry, including secondary
// visibility and shadow rays. The device uses the existing 16x16 page lookup.
// The CPU batches sixteen adjacent pages per request to keep section metadata
// and transfer counts small. No ray feedback, guessed LOD or missing-page colour.
namespace residency {
constexpr unsigned side=64, tiles=side/16, bytes=side*side*4;
constexpr unsigned missing=~0u;
using Footprint=std::vector<unsigned>;

inline bool supported(unsigned w,unsigned h) {
    return w>=side && w<=32768 && !(w&(w-1)) && h>=side && h<=32768 && size_t(w)*h<=(1ull<<28);
}

struct Group {
    unsigned users{}, slot{missing}, stamp{};
    bool pending{}, edited{}, material{};
};

class Cache {
    unsigned w{},h{},rows{},columns{},epoch{},live{};
    std::vector<Group> groups;
    std::vector<unsigned> requested;
    std::vector<unsigned> edits;
    bool rebuild{};

    void assign(unsigned id) {
        auto& g=groups[id];
        g.slot=unsigned(slots.size());
        slots.push_back(id);
        unsigned start=unsigned(table.size())+g.slot*side*side;
        for(unsigned y=0;y<tiles;++y) for(unsigned x=0;x<tiles;++x) {
            const unsigned page=(id/columns*tiles+y)*(w/16)+id%columns*tiles+x;
            table[page]=start+256*(y*tiles+x);
        }
    }
    void request(unsigned id) {
        auto& g=groups[id];
        if (!g.pending && g.slot==missing) {
            requested.push_back(id);
            g.pending=true;
        }
    }
public:
    std::vector<unsigned> slots,table;
    std::vector<unsigned> patches, materialPatches;
    unsigned shift{};
    bool active() const { return w!=0; }
    unsigned visible() const { return live; }
    size_t header() const { return table.size()*sizeof(unsigned); }
    size_t size() const { return header()+size_t(slots.size())*bytes; }
    bool changed() const { return rebuild || !requested.empty() || !edits.empty(); }
    bool matches(unsigned width,unsigned height,unsigned uv) const {
        return w==width && h==height && rows==uv;
    }

    void start(unsigned width,unsigned height,unsigned uv) {
        if (!supported(width,height) || !uv || uv>height) throw std::invalid_argument("invalid resident atlas");
        w=width; h=height; rows=uv; columns=w/side;
        shift=0;
        while ((1u<<shift)<w) ++shift;
        unsigned count=columns*((h+side-1)/side);
        table.resize(count*tiles*tiles);
        groups.resize(count);
        slots.reserve(count);
        requested.reserve(count);
        edits.reserve(count);
        patches.reserve(count);
        materialPatches.reserve(count);
        clear();
    }
    void clear() {
        if (!active()) return;
        std::fill(groups.begin(),groups.end(),Group{});
        std::fill(table.begin(),table.end(),unsigned(table.size()));
        slots.clear(); requested.clear(); edits.clear(); patches.clear(); materialPatches.clear();
        // Always supply the origin, also used by untextured proxy geometry.
        assign(0);
        groups[0].users=1;
        live=1;
        epoch=0;
        rebuild=true;
    }
    void refresh() { if (active()) rebuild=true; }

    // Convert a section to a compact set of macrotiles once, before the
    // section's panel models are shared. A two-texel halo covers the packed
    // triangle barycentrics, boundary rounding and a 2x2 leaf footprint.
    Footprint measure(const Quad* quads,unsigned count) {
        Footprint result;
        if (!active() || !quads || !count) return result;
        if (++epoch==0) {
            for (auto& g:groups) g.stamp=0;
            ++epoch;
        }
        std::array<unsigned long long,64> recent{};
        for (unsigned i=0; i<count; ++i) {
            const auto& q=quads[i];
            float left=1.f,right=0.f,top=float(h)/rows,bottom=0.f;
            for (const auto& v:q.v) {
                if (!(v.u>=-2.f && v.u<=3.f && v.v>=-2.f && v.v<=float(h)/rows+2.f)) {
                    // Unsupported numeric ranges cannot prove a smaller footprint.
                    left=top=0;right=1;bottom=float(h)/rows;
                    break;
                }
                left=std::min(left,v.u);right=std::max(right,v.u);
                top=std::min(top,v.v);bottom=std::max(bottom,v.v);
            }
            auto group=[](float f,unsigned n,unsigned limit,float pad) {
                return unsigned(std::clamp(f*n+pad,0.f,float(limit-1)))/side;
            };
            const unsigned x0=group(left,w,w,-2.f), x1=group(right,w,w,2.f);
            const unsigned y0=group(top,rows,h,-2.f), y1=group(bottom,rows,h,2.f);
            // A repeated 1024px sprite must not walk a thousand pages per face.
            const auto key=1ull+x0+(x1<<10ull)+(static_cast<unsigned long long>(y0)<<20)
                                                  +(static_cast<unsigned long long>(y1)<<30);
            auto& previous=recent[(x0*19u+x1*37u+y0*43u+y1*17u)&63u];
            if(previous==key) continue;
            previous=key;
            for(unsigned y=y0;y<=y1;++y) for(unsigned x=x0;x<=x1;++x) {
                const unsigned id=y*columns+x;
                if(groups[id].stamp!=epoch) {
                    groups[id].stamp=epoch;
                    result.push_back(id);
                }
            }
            if(result.size()==groups.size()) break;
        }
        return result;
    }

    void retain(const Footprint& ids) {
        if (!active()) return;
        for (unsigned id:ids) if (!groups[id].users++) {
            ++live;
            request(id);
        }
    }
    void release(const Footprint& ids) {
        if (!active()) return;
        for (unsigned id:ids) if (!--groups[id].users) --live;
        // Keep recently vacated pages until there is enough space to return.
        // This avoids constant remapping between adjacent animation frames.
        if (slots.size()>512 && slots.size()>2*size_t(live)) rebuild=true;
    }
    // An albedo edit may be followed by a material upload to the same
    // slot before the next draw. Merge the dirty planes in either order.
    void edit(unsigned x,unsigned y,unsigned width,unsigned height,bool material=false) {
        if (!active() || !width || !height) return;
        if (width>w || height>h || x>w-width || y>h-height) throw std::invalid_argument("invalid atlas edit");
        for(unsigned j=y/side;j<=(y+height-1)/side;++j)
            for(unsigned i=x/side;i<=(x+width-1)/side;++i) {
                const unsigned id=j*columns+i;
                auto& g=groups[id];
                if (g.slot==missing) continue;
                if (!g.edited) edits.push_back(id);
                g.edited=true;
                g.material|=material;
            }
    }

    // Return the first slot requiring a fresh copy on all planes. Earlier
    // slots remain valid, apart from per-plane updates to existing slots.
    unsigned resolve() {
        const unsigned first=rebuild?0u:unsigned(slots.size());
        patches.clear(); materialPatches.clear();
        if (rebuild) {
            slots.clear();
            std::fill(table.begin(),table.end(),unsigned(table.size()));
            for (unsigned id=0;id<groups.size();++id) {
                auto& g=groups[id];
                g.slot=missing;
                if (g.users) assign(id);
            }
        }
        for (unsigned id:requested) {
            auto& g=groups[id];
            g.pending=false;
            if (g.users && g.slot==missing) assign(id);
        }
        for (unsigned id:edits) {
            auto& g=groups[id];
            if (g.slot<first) {
                patches.push_back(g.slot);
                if (g.material) materialPatches.push_back(g.slot);
            }
            g.edited=g.material=false;
        }
        if (patches.size()>1) std::sort(patches.begin(),patches.end());
        if (materialPatches.size()>1) std::sort(materialPatches.begin(),materialPatches.end());
        requested.clear(); edits.clear();
        rebuild=false;
        return first;
    }

    // Populate device slots directly in pinned staging, from either a dense
    // plane or an already interned material plane. Rows below the last entity
    // sprite can be partial. No additional whole atlas is built here.
    void pack(unsigned first,unsigned count,unsigned char* out,const unsigned char* rgba,
              const materialPage::Plane* plane=nullptr) const {
        if (first>slots.size() || count>slots.size()-first || (!rgba && !plane))
            throw std::invalid_argument("invalid atlas staging span");
        const auto* src=plane?reinterpret_cast<const unsigned char*>(plane->words.data()):rgba;
        const bool compact=plane && plane->shift;
        for (unsigned i=first;i<first+count;++i) {
            const unsigned id=slots[i];
            const unsigned ox=id%columns*side,oy=id/columns*side;
            for (unsigned y=oy;y<oy+side;y+=16) for (unsigned x=ox;x<ox+side;x+=16) {
                if (y>=h) std::memset(out,0,1024);
                else if (compact) {
                    unsigned page=(y/16)*(w/16)+x/16;
                    std::memcpy(out,src+size_t(plane->words[page])*4,1024);
                } else {
                    unsigned n=std::min(16u,h-y);
                    for (unsigned r=0;r<n;++r)
                        std::memcpy(out+r*64,src+4*(size_t(y+r)*w+x),64);
                    if (n<16) std::memset(out+64*n,0,64*(16-n));
                }
                out+=1024;
            }
        }
    }
};
} // namespace residency
