#pragma once
// A deterministic, wet-cell wave solver for local impacts. Replaying a
// capture, stepping through a film and seeking backwards give the same
// field. No texture feedback, camera scroll or world tick is required.
#include "hull.h"
#include <memory>
#include <utility>

namespace weather::ripples {
struct Site : Basin<B> {
    float u=0.f,v=0.f;
    bool same(const Site& b) const {
        return u==b.u && v==b.v && Basin<B>::same(b);
    }
};
inline Site survey(const SurfaceAtlas& atlas,const Wake& event,const WaveField& field) {
    Site s;
    if(!(event.strength>0.f && event.age>=0.f && event.age<3.f)) return s;
    const float x=event.x+field.driftX, z=event.z+field.driftZ;
    const int i=int(std::floor(x)), j=int(std::floor(z));
    s.x=field.cellX+i-RIPPLE_HALF; s.z=field.cellZ+j-RIPPLE_HALF;
    s.u=(x-i+RIPPLE_HALF)*R; s.v=(z-j+RIPPLE_HALF)*R;
    s.survey(atlas,RIPPLE_HALF,RIPPLE_HALF,event.y);
    return s;
}

struct Patch {
    ShoreGraph graph;
    std::vector<float> modes;
    Site site;
    int order=-1;

    void initialize(const Site& s) {
        site=s;
        order=-1;
        if(s.level==empty) return;
        graph.build<B>(s);
        // Deposit at cell centres with the same cubic spline used for
        // optical reconstruction. Renormalize near a reflecting shore.
        modes.reserve((Dispersion::degree+1)*A);
        modes.assign(A,0.f);
        auto spline=[](float t) {
            t=std::abs(t);
            if(t<1.f) return (4.f-6.f*t*t+3.f*t*t*t)/6.f;
            return t<2.f?(2.f-t)*(2.f-t)*(2.f-t)/6.f:0.f;
        };
        float total=0.f;
        for(int z=int(s.v)-2;z<=int(s.v)+2;z++) for(int x=int(s.u)-2;x<=int(s.u)+2;x++) {
            if(s.cell(x,z,s.depth)==0.f) continue;
            total+=modes[z*N+x]=spline(x+.5f-s.u)*spline(z+.5f-s.v);
        }
        if(total>0.f) for(float& v:modes) v/=total;
        order=0;
    }

    // X = I - L/(4 R^2). Each link contributes opposite fluxes, and
    // missing neighbours contribute zero. T_p = 2 X T_{p-1} - T_{p-2}.
    // The basis depends only on the impact site, never on time or power.
    // The source fits in the centre block plus two spline cells on
    // either side. Each graph application reaches one more row. The
    // untouched rows of a new mode are zero from vector::resize.
    static int margin(int p) { return std::max(0,RIPPLE_HALF*R-2-p); }

    void extend(int goal) {
        if(order>=goal) return;
        modes.resize((goal+1)*A);
        while(order<goal) {
            const float* a=modes.data()+order*A;
            const float* b=order?a-A:a;
            float* next=modes.data()+(order+1)*A;
            const int m=margin(order+1);
            if(order) graph.apply<false>(next,a,b,m,N-m);
            else graph.apply<true>(next,a,nullptr,m,N-m);
            ++order;
        }
    }

#if defined(__GNUC__) && !defined(__clang__) && __GNUC__ < 12
    __attribute__((optimize("tree-vectorize")))
#endif
    static void project(float* __restrict dst,const float* __restrict basis,
                        const float* __restrict c,int last,float power) {
        // Eight terms per pass. The matrix is stored mode-major so this
        // is a contiguous SIMD dot product, without indirect gathers.
        std::fill_n(dst,A,0.f);
        int p=0;
        for(;p+7<=last;p+=8) {
            const float* m=basis+p*A;
            const float a=c[p]*power,b=c[p+1]*power,d=c[p+2]*power,e=c[p+3]*power;
            const float f=c[p+4]*power,g=c[p+5]*power,h=c[p+6]*power,k=c[p+7]*power;
            const int skip=margin(p+7)*N;
            for(int i=skip;i<A-skip;i++) {
                const float x=m[i]*a+m[i+A]*b+m[i+2*A]*d+m[i+3*A]*e;
                const float y=m[i+4*A]*f+m[i+5*A]*g+m[i+6*A]*h+m[i+7*A]*k;
                dst[i]+=x+y;
            }
        }
        for(;p<=last;p++) {
            float w=c[p]*power;
            const int skip=margin(p)*N;
            for(int i=skip;i<A-skip;i++) dst[i]+=w*basis[p*A+i];
        }
    }

    void sample(ImpulseTile& out,const Site& s,const Wake& event) {
        if(!site.same(s)) initialize(s);
        if(s.level==empty || event.age==0.f) {
            std::fill_n(out.height,A,0.f);
            return;
        }
        Dispersion::Series c;
        const int last=Dispersion::coefficients(c,event.age,graph.reference);
        extend(last);
        const float ramp=bound((3.f-event.age)*1.5f,0.f,1.f);
        const float a=event.strength*ramp*ramp*(3.f-2.f*ramp);
        project(out.height,modes.data(),c.data(),last,a);
        graph.reflect(out.height);
    }
};

struct Field {
    std::array<Patch,MAX_WAKES> cache;
    std::vector<ImpulseTile> tiles;

    // Heights belong to output slots. The basis cache can move when
    // an event expires, and the final slot may instead contain a hull.
    struct Input {
        Site site;
        float age, strength;
        bool matches(const Site& s,const Wake& e) const {
            return age==e.age && strength==e.strength && site.same(s);
        }
    };
    std::array<Input,MAX_WAKES> previous{};
    int recorded=0;
    std::unique_ptr<Hull> hull;

    unsigned reconstruct(const SurfaceAtlas& atlas,const WaveField& field,const float* camera=nullptr) {
        const bool moving=camera && camera[C_HULL]>0;
        const int valid=std::exchange(recorded,0);
        tiles.resize(field.wakes+int(moving));
        for(int i=0;i<field.wakes;i++) {
            const Wake& event=field.wake[i];
            const Site s=survey(atlas,event,field);
            // The local frame can move while the world-space event stays put.
            s.bind(tiles[i],field);
            if(i<valid && previous[i].matches(s,event)) continue;
            // Dropping the oldest game impact shifts the array. Reuse the
            // matching patch and extend only the missing basis vectors.
            if(!cache[i].site.same(s)) for(int j=i+1;j<MAX_WAKES;j++) {
                if(cache[j].order>=0 && cache[j].site.same(s)) {
                    std::swap(cache[i],cache[j]);
                    break;
                }
            }
            cache[i].sample(tiles[i],s,event);
            previous[i]={s,event.age,event.strength};
        }
        recorded=field.wakes;
        if(!moving) return 0;
        if(!hull) hull=std::make_unique<Hull>();
        const unsigned stamp=hull->sample(tiles.back(),atlas,field,camera);
        if(!stamp) tiles.pop_back();
        return stamp;
    }
};
} // namespace weather::ripples
