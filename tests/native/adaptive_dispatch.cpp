// Compare the bounded counting schedule with the former stable sorting
// definition. A missing tail pixel or stale reconnection mask changes MIS.
#include "../../native/adaptive_dispatch.h"
#include <cassert>
#include <cstdio>
#include <random>

using Bytes=AdaptiveDispatch::Bytes;
static void check(AdaptiveDispatch& p,int w,int h,const Bytes& mode,const Bytes& k,
                  bool recon,const Bytes* mask) {
    p.prepare(w,h,mode,k,recon,mask);
    p.commit();
    const auto* storage=p.ordered.data();
    assert(!p.prepare(w,h,mode,k,recon,mask));
    assert(p.ordered.data()==storage);
    auto rc=[&](unsigned t) { return recon && (!mask || (*mask)[t]); };
    std::vector<unsigned> expected;
    for(unsigned t=0;t<mode.size();++t) if(mode[t]==0) expected.push_back(t);
    std::stable_sort(expected.begin(),expected.end(),[&](unsigned a,unsigned b) {
        return rc(a)!=rc(b)?rc(a):k[a]>k[b];
    });
    assert(expected.size()==p.ptTiles);
    assert(size_t(std::count_if(expected.begin(),expected.end(),rc))==p.reconTiles);
    for(unsigned t=0;t<mode.size();++t) if(mode[t]==1) expected.push_back(t);
    assert(expected==p.ordered && p.bdTiles==expected.size()-p.ptTiles);
    std::vector<unsigned> visited(mode.size());
    for(int g=0;g<2;++g) for(int j=0;j<ADAPT_MAX_K;++j)
        for(unsigned i=0;i<p.launches[g][j];++i) {
            unsigned t=p.ordered.at((g?p.reconTiles:0)+i);
            assert(!mode[t] && rc(t)==(g==0) && k[t]>j && visited[t]==unsigned(j));
            ++visited[t];
        }
    // A sparse fold visits only the reconnection prefix. Verify every
    // destination exactly once, including tiles clipped at the film edge.
    std::vector<unsigned char> folded(size_t(w)*h);
    for(size_t i=0;i<p.reconTiles;++i) {
        const int t=int(p.ordered[i]),cols=(w+15)/16;
        for(int dy=0;dy<16;++dy) for(int dx=0;dx<16;++dx) {
            const int x=t%cols*16+dx,y=t/cols*16+dy;
            if(x<w && y<h) ++folded[size_t(y)*w+x];
        }
    }
    int pt=0,bd=0,samples=0,reconnected=0;
    for(unsigned t=0;t<mode.size();++t) assert(visited[t]==(mode[t]?0:k[t]));
    for(int y=0;y<h;++y) for(int x=0;x<w;++x) {
        const unsigned t=(y/16)*((w+15)/16)+x/16;
        assert(folded[size_t(y)*w+x]==(!mode[t] && rc(t)));
        if(mode[t]==0) {
            ++pt; samples+=k[t];
            if(rc(t)) reconnected+=k[t];
        } else if(mode[t]==1) ++bd;
    }
    assert(p.ptPixels==pt && p.ptSamples==samples && p.bdPixels==bd && p.reconSamples==reconnected);
}

static void halo(const Bytes& src,int cols) {
    const int rows=int(src.size())/cols;
    Bytes expected(src.size()),actual=src;
    int count=0;
    for(int y=0;y<rows;++y) for(int x=0;x<cols;++x) {
        bool active=false;
        for(int j=0;j<rows && !active;++j) for(int i=0;i<cols;++i)
            if(src[j*cols+i] && std::abs(j-y)<=1 && std::abs(i-x)<=1) { active=true; break; }
        count+=active;
        expected[y*cols+x]=active;
    }
    assert(count==AdaptiveDispatch::dilate(actual,cols) && expected==actual);
}

int main() {
    for(unsigned start:{0u,1u,13u,512u,65535u,1000001u}) {
        unsigned next=start,builds=0;
        for(unsigned i=0;i<70000;++i) {
            auto block=AdaptiveDispatch::cameraBlock(start,i);
            assert(block.id==next+1 && block.id<=start+i+1);
            assert(block.train==(i<256));
            if(block.publish) {
                assert(i<256 && i+1==(1u<<builds));
                next=start+i+1;
                ++builds;
            }
        }
        assert(builds==9);
    }
    for(int x=1;x<=4;++x) for(int y=1;y<=4;++y) {
        Bytes mask(x*y);
        for(unsigned bits=0;bits<(1u<<(x*y));++bits) {
            for(int i=0;i<x*y;++i) mask[i]=(bits>>i)&1u;
            halo(mask,x);
        }
    }
    AdaptiveDispatch p;
    std::mt19937 rng(58371);
    for(int trial=0;trial<600;++trial) {
        int w=1+int(rng()%313),h=1+int(rng()%189);
        int count=((w+15)/16)*((h+15)/16);
        Bytes mode(count),k(count,1),mask(count);
        for(int t=0;t<count;++t) {
            mode[t]=trial<3?trial:rng()%3;
            k[t]=mode[t]?1:1+rng()%ADAPT_MAX_K;
            mask[t]=rng()&1;
        }
        check(p,w,h,mode,k,false,nullptr);
        check(p,w,h,mode,k,true,nullptr);
        check(p,w,h,mode,k,true,&mask);
        mask[0]^=1;
        assert(p.prepare(w,h,mode,k,true,&mask));
        check(p,w,h,mode,k,true,&mask);
        check(p,w,h,mode,k,false,&mask);
        halo(mask,(w+15)/16);
        AdaptiveDispatch::dilate(mask,(w+15)/16);
        check(p,w,h,mode,k,true,&mask);
    }
    Bytes m(1),bad(1,0);
    try { p.prepare(1,1,m,bad,false,nullptr); assert(false); }
    catch(const std::logic_error&) {}
    bad[0]=ADAPT_MAX_K+1;
    try { p.prepare(1,1,m,bad,false,nullptr); assert(false); }
    catch(const std::logic_error&) {}
    std::puts("PASS 3600 adaptive layouts, exhaustive halos up to 4x4, partial tiles, sparse folds and launch counts");
}
