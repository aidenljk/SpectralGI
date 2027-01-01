#include "../../native/panel_opacity.h"
#include <cassert>
#include <cstdio>
#include <random>
#include <vector>

using namespace panelOpacity;
static void cached() {
    Cache cache;
    constexpr int side=256;
    std::vector<unsigned char> pixels(4*side*side,255);
    Atlas image{pixels.data(),side,side,side};
    Quad q{};
    q.v[1].u=.5f;
    q.v[2].v=.5f;
    unsigned calls=0;
    auto bake=[&](Triangle t,unsigned n,size_t budget,unsigned expected,unsigned first) {
        Rect extent;
        std::vector<unsigned char> bits(n/4,0xa5);
        auto k=cache.bake(image,t,n,bits.data(),extent,budget,[&](unsigned i){
            ++calls;
            return Rect{0,int(i&63u),64,1+int(i&63u)};
        });
        assert(k==expected && (bits[0]&3u)==first);
        if(k) assert(extent.overlaps(0,1,1,1));
    };
    // Insufficient work leaves ordinary any-hit tests. A later full
    // budget must compute the complete table.
    Triangle t(q,0,image);
    bake(t,64,0,0,Unknown);
    bake(t,64,4096,64,Solid);
    assert(calls==128);
    cache.invalidate(64,16,2,2);
    bake(t,64,0,64,Solid);
    assert(calls==128);
    pixels[3]=95;
    cache.invalidate(0,0,1,1);
    bake(t,64,4096,63,Unknown);
    assert(calls==192);
    bake(t,64,0,63,Unknown);
    assert(calls==192);
    // A patch wholly inside a formerly unknown cell must also be seen.
    pixels[3]=96;
    cache.invalidate(0,0,1,1);
    bake(t,64,4096,64,Solid);
    bake(t,256,16384,256,Solid);
    assert(calls==512);
    for(int j=1;j<=80;j++) {
        q.v[0].u=j/256.f;
        bake(Triangle(q,0,image),64,4096,64,Solid);
    }
    assert(calls==512+80*64);
    bake(t,64,4096,64,Solid);
    assert(calls==512+81*64);
}
static void indexed() {
    Indexed atlas;
    atlas.pack({0,1,2},0);
    assert(atlas.indices.empty());
    atlas.pack({1,2,3},2);
    assert(atlas.indices.empty());
    std::mt19937 rng(5195);
    for (unsigned n:{1u,2u,13u,128u,256u}) for (unsigned width:{16u,64u,256u,1024u}) {
        std::vector<unsigned char> original(n*width);
        for (unsigned i=0;i<n;++i) {
            if (i>0 && i%3) std::copy_n(original.begin(),width,original.begin()+i*width);
            else for (unsigned j=0;j<width;++j) original[i*width+j]=rng()&255;
        }
        atlas.pack(original,width);
        assert(atlas.indices.size()==n && atlas.patterns.size()==(1+(n-1)/3)*width);
        auto table=atlas.patterns;
        for (unsigned i=0;i<n;++i) {
            const unsigned k=atlas.indices[i]*width;
            assert(k+width<=atlas.patterns.size());
            assert(!std::memcmp(atlas.patterns.data()+k,original.data()+i*width,width));
        }
        std::rotate(original.begin(), original.begin()+width, original.end());
        atlas.pack(original,width);
        assert(atlas.patterns==table);
        assert(!std::memcmp(atlas.patterns.data()+atlas.indices[0]*width,original.data(),width));
    }
}

int main() {
    indexed();
    cached();
    std::mt19937 random(5440);
    const int w=101,h=132,rows=88;
    std::vector<unsigned char> pixels(w*h*4);
    for (int y=0;y<h;++y) for (int x=0;x<w;++x)
        pixels[4*(y*w+x)+3]=((x/25)^(y/37))%2?95:96;
    Atlas a{pixels.data(),w,h,rows};
    unsigned fast=0;
    size_t budget=1u<<30;
    for (int i=0;i<20000;++i) {
        const float x=float(random()%w),y=float(random()%h);
        auto v=[&]() -> Uv { return {x+int(random()%13)-6,y+int(random()%13)-6}; };
        Uv p=v(),q=v(),r=v();
        auto rect=bounds(a,p,q,r);
        State state=classify(a,rect,budget);
        if (state==Unknown) continue;
        ++fast;
        for (int j=0;j<40;++j) {
            float b=float(random()%1025)/1024,c=(1.f-b)*float(random()%1025)/1024;
            int u=std::clamp(int(p.u+b*(q.u-p.u)+c*(r.u-p.u)),0,w-1);
            int t=std::clamp(int(p.v+b*(q.v-p.v)+c*(r.v-p.v)),0,h-1);
            assert(rect.overlaps(u,t,1,1));
            assert((state==Solid)==(pixels[4*(t*w+u)+3]>=96));
        }
    }
    assert(fast>5000);
    budget=0;
    assert(classify(a,{1,1,3,3},budget)==Unknown);
    Quad sample{};
    sample.v[0].u=1.01f;
    assert(!Triangle(sample,0,a).valid);
    sample.v[0].u=0.f; sample.v[0].v=1.25f;
    Triangle tri(sample,0,a);
    assert(tri.valid && tri.at(0,0).v==110.f);
    std::printf("PASS %u conservative micromap cells, guards, invalid UVs and vertical scale\n",fast);
}
