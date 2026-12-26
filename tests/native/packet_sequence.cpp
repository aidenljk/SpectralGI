#include "../../native/spectrum.cuh"
#include "../../native/transport/packet_sequence.h"
#include <array>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>

namespace {
void permutation() {
    constexpr unsigned n=1u<<24;
    std::vector<bool> seen(n);
    for(unsigned i=0;i<n;++i) {
        const unsigned j=detector::groupedWord(i);
        assert(j<n && !seen[j]);
        seen[j]=true;
    }
    std::array<unsigned,4096> inverse{};
    for(unsigned i=0;i<inverse.size();++i) inverse[packetOrder[i]]=i;
    for(unsigned key=0;key<12;++key) {
        unsigned pos[4096]{};
        for(unsigned round:{0u,1u,15u,16u,34u}) {
            bool used[4096]{};
            for(unsigned i=0;i<4096;++i) {
                const detector::Sampler s(key,7,round*4096+i);
                const unsigned id=detector::packetBits(s);
                const unsigned group=(id>>10)&4095u;
                assert(id<n && !used[group]);
                used[group]=true;
                pos[i]=inverse[group];
                for(unsigned k=1;k<=12;++k)
                    assert((pos[i]>>k)==(pos[(i>>k)<<k]>>k));
            }
        }
    }
}

struct Moment {
    double x=0,y=0,z=0,squared=0;
    void add(V v) {
        x+=v.x; y+=v.y; z+=v.z;
        squared+=double(v.x)*v.x+double(v.y)*v.y+double(v.z)*v.z;
    }
    double spread(double n) const {return (squared-(x*x+y*y+z*z)/n)/n;}
};

void compare(int kind,const char* name,double maxRatio) {
    constexpr int trials=65536,spp=4;
    Moment fixed{},single{};
    for(int p=0;p<trials;++p) {
        V sum=gray(0.f);
        for(int pass=0;pass<spp;++pass) {
            const detector::Sampler s(p,107,pass);
            const Wavelengths w=balancedPacket(float(detector::packetBits(s))*(1.f/16777216.f));
            SP value=sp(1.f);
            for(int i=0;i<NW;++i) {
                const float l=w.l[i];
                if(kind==1) value.v[i]=.05f+.88f/(1.f+expf(-(l-613.f)*.12f));
                if(kind==2) value.v[i]=expf(-(l-468.f)*(l-468.f)/18.f);
            }
            const V c=spectrumToRgb(value,w);
            single.add(c);
            sum=sum+c;
        }
        fixed.add(sum*(1.f/spp));
    }
    const double ratio=fixed.spread(trials)*spp/single.spread(trials*spp);
    printf("%s variance relative to 4 independent packets %.6g\n",name,ratio);
    assert(ratio>0. && ratio<maxRatio);
}
} // namespace

int main() {
    permutation();
    compare(0,"flat",.77);
    compare(1,"red edge",.25);
    compare(2,"468 nm",.85);
    puts("PASS exact 24-bit ticket permutation and nested spectral groups");
}
