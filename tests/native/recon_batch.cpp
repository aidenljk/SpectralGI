// Verify every scheduled sample and the actual scratch reduction against a
// serial, signed-RGB reference. No renderer, CUDA context or scene required.
#include "../../native/adaptive_dispatch.h"
#include "../../native/recon_batch.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>
#include <vector>

namespace {
using Bytes=AdaptiveDispatch::Bytes;
using Slots=std::array<F4,reconBatch::slots>;

float random(std::mt19937& g) {
    return std::ldexp(float(int(g()%65535u)-32767),int(g()%30u)-36);
}
F4 entry(std::mt19937& g) {
    return {random(g),random(g),random(g),std::fabs(random(g))};
}
void reference(F4& acc,F4 value) {
    acc.x+=value.x; acc.y+=value.y; acc.z+=value.z;
    acc.w=std::max(acc.w,value.w);
}
void validate(F4 a,F4 b,double l1,bool exact) {
    assert(std::isfinite(a.x+a.y+a.z+a.w));
    assert(a.w==b.w);
    const double budget=exact?0.:8.*1.1920929e-7*l1;
    assert(std::fabs(double(a.x)-b.x)<=budget);
    assert(std::fabs(double(a.y)-b.y)<=budget);
    assert(std::fabs(double(a.z)-b.z)<=budget);
}
}

int main() {
    std::mt19937 randomSource(63570);
    AdaptiveDispatch plan;
    unsigned long long samples=0,visits=0,serial=0,fused=0;
    for(int run=0;run<350;++run) {
        const int w=1+int(randomSource()%101),h=1+int(randomSource()%73);
        const int nx=(w+15)/16,ny=(h+15)/16,nt=nx*ny;
        Bytes mode(nt),k(nt,1),mask(nt);
        for(int i=0;i<nt;++i) {
            mode[i]=run<2*ADAPT_MAX_K?0:randomSource()%3;
            k[i]=run<2*ADAPT_MAX_K?1+run%ADAPT_MAX_K:1+randomSource()%ADAPT_MAX_K;
            mask[i]=run%3?randomSource()%2:1;
        }
        if(run&1) AdaptiveDispatch::dilate(mask,nx);
        plan.prepare(w,h,mode,k,true,&mask);
        plan.commit();
        std::vector<Slots> scratch(w*h);
        std::vector<unsigned> seen(w*h),written(w*h);
        std::vector<std::array<F4,ADAPT_MAX_K>> source(w*h);
        for(auto& group:source) for(auto& value:group) value=entry(randomSource);
        // A stale scratch slot must never be read for k smaller than four.
        for(auto& group:scratch) for(auto& slot:group) slot={NAN,NAN,NAN,NAN};
        const auto& prefix=plan.launches[0];
        for(unsigned n:prefix) if(n) ++serial;
        unsigned launched=0;
        for(int j=0;j<ADAPT_MAX_K && prefix[j];j+=reconBatch::slots) {
            ++fused;
            const int tag=-(j+1);
            const int rows=reconBatch::rows(prefix.data(),j);
            assert(rows>=1 && rows<=4);
            std::fill(written.begin(),written.end(),0u);
            for(unsigned z=0;z<prefix[j];++z) {
                const int tile=plan.ordered[z];
                // Deliberately reverse execution order within each batch.
                for(int idY=16*rows-1;idY>=0;--idY) for(int idX=15;idX>=0;--idX) {
                    int x=tile%nx*16+idX,y=tile/nx*16+idY%16;
                    if(x>=w || y>=h) continue;
                    const int at=y*w+x;
                    const int sample=reconBatch::index(tag,idY/16);
                    if(sample>=k[tile]) continue;
                    assert(sample>=0 && sample<ADAPT_MAX_K);
                    const unsigned bit=1u<<sample,slot=1u<<(sample%4);
                    assert(!(seen[at]&bit) && !(written[at]&slot));
                    seen[at]|=bit; written[at]|=slot;
                    reconBatch::store(scratch[at].data(),sample,source[at][sample]);
                    ++launched;
                }
            }
        }
        assert(double(launched)==plan.reconSamples);
        samples+=launched;
        for(int at=0;at<w*h;++at) {
            int t=at/w/16*nx+(at%w)/16;
            if(mode[t] || !mask[t]) { assert(!seen[at]); continue; }
            int n=k[t];
            assert(seen[at]==(1u<<n)-1);
            auto actual=reconBatch::finish(scratch[at].data(),n);
            F4 sum{},even{},odd{};
            double bound=0.;
            for(int j=0;j<n;++j) {
                const F4 v=source[at][j];
                reference(sum,v); reference((j&1)?odd:even,v);
                bound+=std::fabs(v.x)+std::fabs(v.y)+std::fabs(v.z);
            }
            validate(actual.all,sum,bound,n<=4);
            validate(actual.even,even,bound,n<=4);
            validate(actual.odd,odd,bound,n<=4);
            ++visits;
        }
    }
    assert(samples>visits && fused<serial);
    std::printf("PASS 350 layouts, %llu samples, %llu folds, %llu serial vs %llu batched launches\n",
                samples,visits,serial,fused);
}
