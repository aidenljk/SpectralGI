#pragma once
// Host only. Minecraft submits already baked quads in section space. Recover
// translations only when every input position can be reconstructed exactly.
// No dependence on block names, source model ids or the game's object lifetime.
#include "shared.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <functional>
#include <unordered_map>
#include <vector>

namespace panelModel {

using Cell=std::array<int,3>;

inline bool isPanel(const Quad& q) {
    // Includes solid support faces of the same model without tagging
    // them as foliage for scattering or transmission.
    return (q.material&0x3ffu)==0x304u || (q.material&0xff7ffbu)==0x200u;
}

// A matching, unprofiled baked model can mark its first face. An
// overhanging card need not have its centre in the owning block.
// This hint only suggests partitions; every byte must still round trip.
inline bool start(const Quad& q) {
    unsigned m=q.material&0xffffffu;
    return m==0x8200u || m==0x8204u || m==0x8304u || m==0x8704u;
}

inline Cell pivot(const Quad* data, unsigned n) {
    double x=0,y=0,z=0;
    for (unsigned i=0;i<n;++i) for(const auto& v:data[i].v) {
        x+=v.x; y+=v.y; z+=v.z;
    }
    auto place=[n](double sum) {
        return sum>=0 && sum<64*n ? int(sum/(4*n)) : sum<0 ? 0 : 15;
    };
    return {place(x),place(y),place(z)};
}

inline Cell cell(const Quad& q) {
    float x=0,y=0,z=0;
    for (const auto& v:q.v) { x+=v.x; y+=v.y; z+=v.z; }
    if (!(x>=0 && x<64 && y>=0 && y<64 && z>=0 && z<64)) return {-1,-1,-1};
    return {int(x*.25f),int(y*.25f),int(z*.25f)};
}

struct Model {
    std::vector<Quad> faces;
    size_t hash{};
    // Per-axis set of integral cell offsets at which we must reproduce the
    // captured float. Adding the same baked point to 1 and 15 can round to
    // different local coordinates. A tolerance would erase real thin details.
    std::array<unsigned,3> used{};
    void key(Cell offset) {
        for(int k=0;k<3;++k) used[k]=1u<<offset[k];
        // A cheap candidate key only. Check all bytes before sharing.
        const auto& q=faces.front();
        hash=std::hash<float>{}(q.v[0].u) ^ (std::hash<float>{}(q.v[0].v)<<1) ^
             size_t(q.material) ^ (faces.size()<<10);
        // Different rotations often share the very same first UV.
        // This coarse bucket only shortens the collision chain.
        for (size_t j:{size_t(0),faces.size()-1}) {
            const auto& v=faces[j].v[0];
            auto bin=[](float x){return unsigned(8.f*x+16.5f);};
            hash=hash*65599u+(bin(v.x)|(bin(v.y)<<6)|(bin(v.z)<<12));
        }
    }
    static bool equal(float a,float b) { return !std::memcmp(&a,&b,sizeof(a)); }
    static bool fits(float a,float b,unsigned mask) {
        if (equal(a,b)) return true;
        for (unsigned i=0;mask;++i,mask>>=1)
            if ((mask&1) && !equal(a+float(i),b+float(i))) return false;
        return true;
    }
    bool reproduces(const Model& other) const {
        return match(other,nullptr);
    }
    // The cached GPU asset is immutable. Only a pending model may refine
    // a coordinate, and only if it round-trips at *all* previous placements.
    bool match(const Model& other,Model* refined) const {
        if (faces.size()!=other.faces.size()) return false;
        if (!std::memcmp(faces.data(),other.faces.data(),faces.size()*sizeof(Quad))) return true;
        auto axis=[&](float a,float b,int k,float* replacement) {
            if (fits(a,b,other.used[k])) return true;
            if (!replacement) return false;
            if (fits(b,a,used[k])) { *replacement=b; return true; }
            // The largest float spacing in the accepted [-2,18] range
            // is 2^-19. Rounding cells farther apart cannot intersect.
            if ((used[k]&other.used[k]) || fabsf(b-a)>0x1p-19f) return false;
            // If one placement rounds exactly onto the other bin's
            // open boundary, neither extracted float need suffice.
            for (float m:{std::nextafter(a,b),std::nextafter(b,a),(a+b)*.5f}) {
                if (fits(m,a,used[k]) && fits(m,b,other.used[k])) {
                    *replacement=m;
                    return true;
                }
            }
            return false;
        };
        for (size_t i=0;i<faces.size();++i) {
            auto& a=faces[i]; auto& b=other.faces[i];
            if (a.material!=b.material) return false;
            for (int v=0;v<4;++v) {
                auto& s=a.v[v]; auto& t=b.v[v];
                auto out=refined?&refined->faces[i].v[v]:nullptr;
                if (!equal(s.u,t.u) || !equal(s.v,t.v) || s.rgba!=t.rgba ||
                    !axis(s.x,t.x,0,out?&out->x:nullptr) || !axis(s.y,t.y,1,out?&out->y:nullptr) ||
                    !axis(s.z,t.z,2,out?&out->z:nullptr)) return false;
            }
        }
        return true;
    }
    bool merge(const Model& other,Model& work) {
        if (!reproduces(other)) {
            work.faces=faces;
            if (!match(other,&work)) return false;
            faces.swap(work.faces);
        }
        for(int k=0;k<3;++k) used[k]|=other.used[k];
        return true;
    }
};
struct Copy {
    Cell offset;
    unsigned first,model,tint,flat;
};
struct Plan {
    std::vector<Model> models;
    std::vector<Copy> copies;
    unsigned prefix{};
};

inline bool local(float& value,int delta) {
    const float before=value;
    value-=float(delta);
    return Model::equal(value+float(delta),before) && value>=-2.f && value<=3.f;
}

inline Plan collect(const Quad* data,unsigned count) {
    if (count<32 || !isPanel(data[count-1])) return {};
    unsigned first=count;
    while (first && isPanel(data[first-1])) --first;
    if (count-first<32) return {};
    Plan plan;
    plan.prefix=first;
    std::unordered_multimap<size_t,unsigned> lookup;
    Model scratch,work;
    for (unsigned begin=first;begin<count;) {
        unsigned end=begin+1;
        Cell offset{};
        if (start(data[begin])) {
            while (end<count && end-begin<=128 && !start(data[end])) ++end;
            offset=pivot(data+begin,end-begin);
        } else {
            offset=cell(data[begin]);
            while (end<count && !start(data[end])) {
                if (cell(data[end])==offset) { ++end; continue; }
                if (end-begin<4 || end-begin>=128) break;
                // A front and back, or a single side of a twig, may sit
                // just over a cell boundary. Never drop or move such faces.
                unsigned resume=end+1;
                while (resume<count && resume<=end+2 && !start(data[resume]) && cell(data[resume])!=offset) ++resume;
                if (resume>=count || resume>end+2 || start(data[resume])) break;
                end=resume+1;
            }
        }
        if (offset[0]<0 || plan.copies.size()>=4096) return {};
        // A large number of single quads would cost more IAS work than it saves.
        if (end-begin<3 || end-begin>128) return {};
        const unsigned tint=data[begin].v[0].rgba;
        bool flat=true;
        scratch.faces.assign(data+begin,data+end);
        for (auto& q:scratch.faces) for (auto& v:q.v) {
            if (!local(v.x,offset[0]) || !local(v.y,offset[1]) || !local(v.z,offset[2])) return {};
            flat=flat && v.rgba==tint;
        }
        // A uniform biome colour belongs to the placement. Varying vertex
        // colours remain part of the exact key, including their alpha bytes.
        if (flat) for (auto& q:scratch.faces) for (auto& v:q.v) v.rgba=~0u;
        scratch.key(offset);
        auto range=lookup.equal_range(scratch.hash);
        auto p=range.first;
        while (p!=range.second && !plan.models[p->second].merge(scratch,work)) ++p;
        unsigned model=unsigned(plan.models.size());
        if (p==range.second) {
            if (model>=160) return {};
            lookup.emplace(scratch.hash,model);
            plan.models.push_back(scratch);
        } else model=p->second;
        plan.copies.push_back({offset,begin,model,tint,unsigned(flat)});
        begin=end;
    }
    // Avoid replacing a section by many slightly different small GASes.
    if (plan.models.size()*4>plan.copies.size()) {
        // Dense crowns with many rotations need fewer repeats to
        // amortize a model build. Charge fixed setup and placement costs
        // in equivalent quad records in addition to unique geometry.
        size_t unique=0;
        for (const auto& model:plan.models) unique+=model.faces.size();
        if (count-first < unique*3/2+plan.models.size()*8 + plan.copies.size()*2) return {};
    }
    return plan;
}
} // namespace panelModel
