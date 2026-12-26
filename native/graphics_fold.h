#pragma once
#include "graphics_archive.h"
#include "graphics_eval.cuh"

// A frame can be on the dark side of a daylight mask, outside a storm
// or between flashes. Drop terms proved to have zero weight before
// running the same verified expression millions of times. Preserve
// stage presence even for the identity, since the meaning of "value"
// can depend on which stages are installed.
namespace graphics::fold {
struct Term {
    int begin,ops;
    bool known;
    V value;
    bool zero() const { return known && value.x==0 && value.y==0 && value.z==0; }
    bool one() const { return known && value.x==1 && value.y==1 && value.z==1; }
};

// Avoid equality decisions that depend on whether denormals are flushed.
// Smoothstep uses a >= step when both endpoints are equal. In an ordinary
// ramp only the fully dark end is used here, including reversed edges.
inline bool ordinary(float x) { return x==0 || std::abs(x)>1.e-25f; }
inline bool dark(float a,float b,float x) {
    if(!ordinary(a) || !ordinary(b) || !ordinary(x)) return false;
    if(a==b) return x<a;
    return std::abs(b-a)>1.e-25f && (b>a ? x<=a : x>=a);
}

struct Extent { int read,written; };
inline Extent stage(const View& view,F4* code,int immersed=-1) {
    const int count=int(code->y);
    // Photo post and the wavelength proposal have a separate sampling
    // contract. Pass the entire stage through, including curve payloads.
    const bool post=code->x==Post;
    const bool skip=(post && immersed<0) || code->x==Wavelength || count<2;
    int src=1,dst=1,ops=0,sp=0;
    Term stack[STACK];
    for(int i=0;i<count;i++) {
        const F4 w=code[src];
        const int op=int(w.x), n=operands(op), size=op==Curve?1+(int(w.w)+3)/4:1;
        const int from=src;
        src+=size;
        if(skip) continue;
        sp-=n;
        const Term a=n>0?stack[sp]:Term{}, b=n>1?stack[sp+1]:Term{}, c=n>2?stack[sp+2]:Term{};
        Term t=n?a:Term{dst,ops,true,{}};
        t.known=false;
        auto known=[&](V v) { t.known=true; t.value=bound(v,-1.e7f,1.e7f); };
        switch(op) {
            case Constant: known(vec(w.y,w.z,w.w)); break;
            // Post variants are cached across frames. Only the binary
            // medium is fixed. Never bake weather, time or the lunar phase.
            case Underwater: if(post) known(gray(float(immersed))); break;
            case Sun: if(!post) known(color3(view.sun)); break;
            case Daylight: if(!post) known(gray(view.sun.w)); break;
            case Time: if(!post) known(gray(view.weather.x)); break;
            case Rain: if(!post) known(gray(view.weather.y)); break;
            case Thunder: if(!post) known(gray(view.weather.z)); break;
            case Wetness: if(!post) known(gray(view.weather.w)); break;
            case Wind: if(!post) known(color3(view.wind)); break;
            case Sub: if(post && a.one() && b.one()) known(gray(0)); break;
            case Neg: if(a.known) known(-a.value); break;
            case Swizzle:
                if(a.known) known(vec(component(a.value,int(w.y)),component(a.value,int(w.z)),component(a.value,int(w.w))));
                break;
            case Smoothstep:
                if(a.known && b.known && c.known &&
                   dark(a.value.x,b.value.x,c.value.x) && dark(a.value.y,b.value.y,c.value.y) &&
                   dark(a.value.z,b.value.z,c.value.z)) known(gray(0));
                break;
            case Mul: if(a.zero() || b.zero()) known(gray(0)); break;
            case Div: if(a.zero() || b.zero()) known(gray(0)); break;
            default: break;
        }

        if((op==Mix && c.zero()) || ((op==Add || op==Sub) && b.zero()) || (op==Mul && b.one())) {
            dst=b.begin;
            ops=b.ops;
            // The first operand on the stack is already the result.
        } else if(n && t.zero()) {
            dst=t.begin;
            ops=t.ops;
            code[dst++]={Constant,0,0,0};
            ++ops;
            stack[sp]=t;
        } else {
            if(dst!=from) std::memmove(code+dst,code+from,sizeof(F4)*size);
            dst+=size;
            ++ops;
            stack[sp]=t;
        }
        ++sp;
    }
    if(skip) return {src,src};
    code->y=float(ops);
    return {src,dst};
}

// The caller supplies a verified, per-frame copy. A stage never grows
// and only deletes complete subexpressions. Recheck before any upload.
inline void frame(Archive& a,const float* camera) {
    if(a.words.empty()) return;
    const View view=a.bind(nullptr,camera);
    int dst=1,src=1,ops=0;
    while(src<int(a.words.size())) {
        auto* p=a.words.data()+src;
        const auto extent=stage(view,p);
        ops+=int(p->y);
        if(src!=dst) std::memmove(a.words.data()+dst,p,extent.written*sizeof(F4));
        src+=extent.read;
        dst+=extent.written;
    }
    if(src==dst) return;
    a.words.resize(dst);
    a.words[0].w=float(ops);
    // Preserve the original update cadence. Dropping a now-inactive
    // time input can otherwise delay a sky refresh inside an angle bin.
    const auto inputs=a.inputs;
    a.verify();
    a.inputs=inputs;
}
// Create variants once per device upload. Only a shorter, independently
// verified post expression may be selected. The archived program and the
// wavelength prefix are untouched, including offsets of later stages.
inline PostVariants livePost(const Archive& a,const std::vector<F4>& table,std::vector<F4>& data) {
    PostVariants variants{};
    const int start=a.view.offset[Post];
    if(!start || a.words[start].y<2) return variants;
    const auto& original=table.empty()?a.words:table;
    for(int wet=0;wet<2;++wet) {
        Archive copy;
        copy.words.assign(a.words.begin()+start-1,a.words.end());
        const auto extent=stage(a.view,copy.words.data()+1,wet);
        if(extent.written>=extent.read) continue;
        copy.words.resize(extent.written+1);
        copy.words.front()={MAGIC,VERSION,1,copy.words[1].y};
        copy.verify();
        if(data.empty()) data=original;
        if(data.size()>65535u) break; // Device offsets are 16-bit.
        variants.side[wet]={static_cast<unsigned short>(data.size()),copy.view.mask&(PostReads|PostWater)};
        data.insert(data.end(),copy.words.begin()+1,copy.words.end());
    }
    return variants;
}
} // namespace graphics::fold
