#pragma once
#include "../renderer.h"
#include "frame_policy.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>

// Optional, read-only diagnostics for the exact accumulator. With logging
// enabled only, keep a CPU copy of each section, so a rebuilt mesh can be
// compared byte for byte after ordering. No device synchronization.
namespace sgi::historyLog {
inline bool enabled() {
    static const char* option=std::getenv("SPECTRALGI_HISTORY_LOG");
    return option && *option=='1';
}
inline bool watching(int last) {
    return last>=0 && (last&live::Reference) && enabled();
}
inline void section(unsigned long long frame,Key k,const Section* a,const Section* b) {
    const char* reason=!a?"insert":!b?"remove":"replace";
    unsigned gone=0,added=0;
    // Position, UV, packed vertex colour and material of the first
    // changed face, in section space. Report reordered records separately.
    std::vector<Quad> left,right;
    const Quad *old=nullptr,*next=nullptr;
    if(a && b) {
        left=a->host; right=b->host;
        auto less=[](const Quad& x,const Quad& y){return std::memcmp(&x,&y,sizeof(Quad))<0;};
        std::sort(left.begin(),left.end(),less);
        std::sort(right.begin(),right.end(),less);
        size_t i=0,j=0;
        while(i<left.size() || j<right.size()) {
            if(i==left.size() || (j<right.size() && less(right[j],left[i]))) {
                if(!next) next=&right[j];
                ++added; ++j;
            } else if(j==right.size() || less(left[i],right[j])) {
                if(!old) old=&left[i];
                ++gone; ++i;
            } else { ++i; ++j; }
        }
        if(!gone && !added) reason="permutation";
    } else if(a) gone=a->count;
    else if(b) added=b->count;
    std::fprintf(stderr,"[history] frame=%llu section=%d,%d,%d change=%s quads=%u,%u removed=%u added=%u "
        "lights=%zu,%zu revision=%llx,%llx",frame,k[0],k[1],k[2],reason,a?a->count:0,b?b->count:0,
        gone,added,a?a->lights.size():0,b?b->lights.size():0,
        (unsigned long long)(a?a->revision:0),(unsigned long long)(b?b->revision:0));
    auto face=[](const char* name,const Quad* q) {
        if(!q) return;
        const Vertex& p=q->v[0];
        std::fprintf(stderr," %s=%.7g,%.7g,%.7g/%.7g,%.7g/%08x/%08x",name,p.x,p.y,p.z,p.u,p.v,p.rgba,q->material);
    };
    face("before",old); face("after",next);
    std::fputc('\n',stderr);
}
inline void environment(unsigned long long frame,bool program,bool field,bool fog,bool bubbles) {
    std::fprintf(stderr,"[history] frame=%llu program=%d field=%d fog=%d bubbles=%d\n",frame,program,field,fog,bubbles);
}
inline void reset(unsigned long long frame,int prior,const live::Settings& now,const live::Settings& last,
                  const CameraBlock& c,const CameraBlock& prev,bool valid,bool reuse,bool scene,bool terrain) {
    std::fprintf(stderr,"[history] frame=%llu reset prior=%d valid=%d reuse=%d scene=%d terrain=%d flags=%d,%d "
        "size=%dx%d,%dx%d bounces=%d,%d grid=%d,%d medium=%x,%x dlss=%d,%d",frame,prior,valid,reuse,scene,terrain,
        last.flags,now.flags,last.width,last.height,now.width,now.height,last.bounces,now.bounces,last.grid,now.grid,
        last.medium,now.medium,last.dlss,now.dlss);
    for(int i=0;i<CAMERA_FLOATS;++i) if(c[i]!=prev[i])
        std::fprintf(stderr," c%d=%.9g,%.9g",i,prev[i],c[i]);
    std::fputc('\n',stderr);
}
} // namespace sgi::historyLog
