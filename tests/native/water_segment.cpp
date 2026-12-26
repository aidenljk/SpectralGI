#include "../../native/water_segment.cuh"
#include <cassert>
#include <cstdio>
#include <vector>

using namespace waterBeam;

static void partition() {
    // Enumerate flags independently of the sampling routine. Only the
    // estimator changes when secondary segments are disabled.
    for(unsigned flags=0;flags<64;++flags) {
        bool primary=flags&1,bent=flags&2,surface=flags&4,recon=flags&8;
        bool camera=flags&16,secondary=flags&32;
        auto e=estimate(primary,bent,surface,recon,camera,secondary);
        bool direct=primary && !bent && camera;
        bool indirect=bent || (!primary && !surface);
        assert((e!=Other)==(direct || indirect));
        assert((e==Point)==(indirect && (recon || !secondary)));
        assert((e==Segment)==(direct || (indirect && secondary && !recon)));
    }
}

static void probe(float end,float r) {
    const auto s=schedule(end,r);
    assert(s.step>0.f && s.step<=r*1.00001f);
    assert(s.queries>0 && s.queries<=6 && s.queries<=s.slices);
    assert(.25*s.step*s.step+.75*r*r<=1.00001*r*r);
    assert(locate(s,0.f)==0 && locate(s,std::nextafter(end,0.f))==s.slices-1);
    std::vector<unsigned> visits(s.slices);
    int offsets=8*s.slices;
    double integral=0,reference=0;
    auto response=[&](int i) { return std::exp(-double(i+.5)*s.step*.12)*(i%7+1); };
    for(int m=0;m<s.slices;++m) {
        reference+=response(m);
        assert(locate(s,(m+.5f)*s.step)==m);
    }
    for(int i=0;i<offsets;++i) {
        float u=(float(i)+.5f)/offsets;
        int prev=-1;
        for(int j=0;j<s.queries;++j) {
            int m=choose(s,j,u);
            assert(m>prev && m<s.slices);
            ++visits[m];
            integral+=s.stride*response(m);
            prev=m;
        }
    }
    for(auto n:visits) assert(n==unsigned(8*s.queries));
    assert(std::abs(integral/offsets-reference)<1.e-6*reference);
}

int main() {
    partition();
    probe(1.e-6f,.02f);
    for(int n=1;n<=513;++n) {
        probe(n,.5f);
        probe(n*.035f,.035f);
    }
    std::puts("PASS water caustic ownership, bounded hash footprint, half-open slices and attenuation integral");
}
