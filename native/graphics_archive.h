#pragma once
#include "shared.h"
#include <array>
#include <cmath>
#include <cstring>
#include <stdexcept>
#include <vector>

namespace graphics {
// Validate at the native boundary even for code that did not come through the Java compiler
// (loaded scene files and JNI callers). Validate BEFORE any upload or history invalidation.
// An op outside its domain can make a proposal depend on the forward walk
// only and invalidate a bidirectional MIS density. Mirror Op.allowed even
// for archives arriving through JNI without the text compiler.
inline bool allowed(int op,int stage) {
    const bool glazing=stage==Frost || stage==GlassWater;
    const bool particle=stage==Precipitation || stage==Streak;
    const bool surface=(stage>=Albedo && stage<=F0) || stage==Pigment || stage==Sheen || stage==RainFilm || stage==Grain || stage==Snow;
    const bool scatter=stage==BsdfScale || stage==Spectrum || stage==Proposal;
    const bool optical=stage==Conductor || stage==Film || stage==Reflectance;
    switch(op) {
        case Texel: case Tap: case ViewRay: case Underwater: case Moonlight: case WaterPath: return stage==Post;
        case Dir: return stage==Sky || stage==Key || stage==Illuminant || stage==Airglow || particle;
        case Position: return surface || stage==Tag || stage==Illuminant || glazing || particle;
        case ShadingNormal: return surface || stage==Tag || stage==Illuminant || glazing;
        case Uv: return stage==Post || stage==Emission || surface || stage==Tag || stage==Cloud || glazing;
        case Source: return stage==Illuminant || glazing || particle || stage==RainFilm || stage==Snow;
        case BaseColor: if(stage==Illuminant || glazing) return true; [[fallthrough]];
        case Rough: case Metal: case Leaf: case MetalId:
            return surface || scatter || optical || stage==Anisotropy || stage==Tag;
        case MaterialTag: return surface || scatter || optical || stage==Anisotropy;
        case Angle: return scatter;
        case Lambda: return stage==Spectrum || stage==Illuminant || stage==Water || stage==Indices ||
                            optical || stage==Sensor || stage==Wavelength || stage==SkyBands;
        case Blackbody: return stage==Spectrum || stage==Illuminant || stage==Sensor || stage==Wavelength || stage==SkyBands;
        case Depth: case Throughput: return stage==Roulette;
        default: return true;
    }
}
// Compact live alternatives appended after the verified archive and any
// wavelength table. Selecting one must leave all transport offsets alone.
struct PostVariants {
    struct Choice { unsigned short offset{}; Mask reads{}; };
    Choice side[2]{};
    void select(View& v,bool immersed) const {
        const auto& c=side[immersed?1:0];
        if(!c.offset) return;
        v.offset[Post]=c.offset;
        v.mask=(v.mask&~(PostReads|PostWater))|c.reads;
    }
};

struct Archive {
    std::vector<F4> words;
    View view{};
    std::array<unsigned,Stages> inputs{};

    void verify() {
        view={};
        inputs.fill(0);
        if (words.empty()) return;
        auto check=[](bool ok) { if (!ok) throw std::invalid_argument("invalid graphics program"); };
        auto integer=[&](float x,int hi) {
            check(x>=0 && x<=hi && x==std::floor(x));
            return int(x);
        };
        check(words.size()<=MAX_WORDS);
        for (auto w:words) {
            check(std::abs(w.x)<=1.e7f && std::abs(w.y)<=1.e7f && std::abs(w.z)<=1.e7f && std::abs(w.w)<=1.e7f);
        }
        const auto header=words.front();
        check(header.x==MAGIC && header.y==VERSION);
        const int stages=integer(header.z,Stages);
        int operations=integer(header.w,Stages*LIMIT);
        check(stages>0 && 1+stages+operations<=int(words.size()));
        size_t pos=1;
        for (int s=0;s<stages;++s) {
            check(pos<words.size());
            const auto entry=words[pos];
            const int stage=integer(entry.x,Stages-1), count=integer(entry.y,LIMIT);
            check(count>0 && pos+1+count<=words.size() && !(view.mask&bit(stage)));
            view.mask|=bit(stage);
            view.offset[stage]=static_cast<unsigned short>(pos++);
            operations-=count;
            int sp=0;
            for (int i=0;i<count;++i) {
                check(pos<words.size());
                const F4 w=words[pos++];
                const int op=integer(w.x,Operations-1);
                check(allowed(op,stage));
                if(op>=Time && op<=Wind) inputs[stage]|=1u<<op;
                if(op==Tap) view.mask|=PostReads;
                if(op==WaterPath) view.mask|=PostWater;
                if (op==Swizzle) { integer(w.y,2); integer(w.z,2); integer(w.w,2); }
                if(op==Curve) {
                    const int n=integer(w.w,MAX_KNOTS);
                    check(n>=2 && w.z>=MIN_STEP);
                    pos+=(n+3)/4;
                    check(pos<=words.size());
                    const F4 last=words[pos-1];
                    if(n%4==1) check(last.y==0.f);
                    if(n%4==1 || n%4==2) check(last.z==0.f);
                    if(n%4) check(last.w==0.f);
                }
                sp-=operands(op);
                check(sp>=0 && sp<STACK);
                ++sp;
            }
            check(sp==1);
        }
        check(pos==words.size() && operations==0);
    }
    // Only inputs actually read by a sky stage should invalidate its cached texture.
    unsigned environmentInputs(Stage s) const { return inputs[s]; }
    bool same(const Archive& other) const {
        return inputs==other.inputs && words.size()==other.words.size() && (words.empty() ||
               std::memcmp(words.data(),other.words.data(),words.size()*sizeof(F4))==0);
    }
    View bind(const F4* data,const float* c,double x=0.,double z=0.) const {
        View v=view;
        if (v.mask) {
            v.words=data;
            v.sun={c[14],c[15],c[16],c[C_DAYLIGHT]};
            v.weather={c[C_TIME],c[C_RAIN],c[C_THUNDER],c[C_WET]};
            v.wind={std::cos(c[C_WIND])*c[C_SPEED],0.f,std::sin(c[C_WIND])*c[C_SPEED],0.f};
            v.originX=float(std::remainder(x,4096.));
            v.originZ=float(std::remainder(z,4096.));
        }
        return v;
    }
};
} // namespace graphics
