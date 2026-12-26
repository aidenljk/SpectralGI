// A normal-mapped floor under water can put neighbouring wavelengths on
// different sides of the view-dependent shading-normal fallback. Exercise
// the actual reconnection roots, not a set of unrelated test directions.
#include "../../native/offline.cpp"
#include <cmath>
#include <cstdio>
#include <cstdlib>

using namespace offline;

namespace {
struct Film {
    float filmDensity(float,float) const { return 1.f; }
};
void check(bool ok,const char* why) {
    if(!ok) { std::fprintf(stderr,"FAIL %s\n",why); std::exit(1); }
}
const V up={0.f,1.f,0.f};
const V eye={-20.f,4.f,0.f};
const V entry={0.f,0.f,0.f};

Wavelengths packet(int h) {
    Wavelengths w{};
    for(int k=0;k<NW;++k) {
        w.l[k]=410.f+90.f*((k+h)%NW);
        w.pdf[k]=1.f;
    }
    return w;
}
ReconMem resolve(Wavelengths w,V target,V start) {
    ReconMem m{};
    m.rs.s0=start;
    m.rs.face=up;
    m.rs.material=3u;
    m.rs.clearArea=1.f;
    m.rs.b={0u,3u,{3u,0u}};
    m.rs.entrance={0u,0u};
    SP weight;
    check(reconResolve(Film{},Film{},m,eye,target,false,up,3u,w,weight,false),"root family");
    for(int i=0;i<NW;++i) check(m.dens[i]>0,"reachable root");
    m.lw.d=sp(.5f); m.lw.f=sp(.04f);
    return m;
}
Bsdf oriented(const LaneWo& l,int i) {
    Bsdf m{};
    m.ng=up;
    m.ns=dot3(l.nsRaw,l.wo[i])>1.e-4f?l.nsRaw:up;
    m.diffuse=gray(.5f); m.f0=gray(.04f);
    m.exterior=3u;
    m.alpha=.25f;
    m.pSpec=specularProbability(m,dot3(m.ns,l.wo[i]),l.wo[i]);
    return m;
}
}

int main() {
    params={}; cpuOffline={}; params.offline=&cpuOffline;
    cpuOffline.strict=1; cpuOffline.waterDispersion=1; cpuOffline.reconnect=1;
    params.width=160; params.height=90;
    auto* c=params.camera;
    c[0]=eye.x; c[1]=eye.y;
    const V d=unit(entry-eye);
    c[3]=d.x; c[4]=d.y; c[8]=1.f; c[9]=-d.y; c[10]=d.x;
    c[12]=.4f; c[13]=16.f/9.f; c[C_SUN+1]=1.f; c[C_TIME]=-1.f;
    const V x=entry+solveInterface(d,up,1.f,waterIndex(packet(0).l[0])).refracted*2.5f;
    const auto family=resolve(packet(0),x,entry);
    const V mid=unit(family.lw.wo[0]+family.lw.wo[3]);
    const V raw=unit(vec(mid.y,-mid.x,0.f));
    double total=0,miss=0,unsupported=0,peak=0;
    constexpr int heights=80,angles=144;
    int accessible=0;
    for(int h=0;h<NW;++h) {
        const auto w=packet(h);
        ReconMem m=resolve(w,x,eye+family.sk[h]);
        LaneWo& l=m.lw;
        l.nsRaw=raw;
        Scatter v{};
        v.wo=l.wo[0]; v.bsdf=oriented(l,0);
        int fallback=0;
        for(int k=0;k<NW;++k) fallback+=dot3(l.wo[k],raw)<=1.e-4f;
        check(fallback>0 && fallback<NW,"mixed normals");
        const float heroProbability=m.dens[0]/m.Zp;
        // Constant, unit incident radiance on the upper hemisphere. No
        // direct-light proposals: this suffix can cross a dielectric.
        for(int a=0;a<angles;++a) for(int j=0;j<heights;++j) {
            const float z=(j+.5f)/heights, r=std::sqrt(1.f-z*z);
            const float phi=(2.f*PI)*(a+.5f)/angles;
            const V wi=vec(r*std::cos(phi),z,r*std::sin(phi));
            const auto e=evalLanes(v,l,wi,w);
            const double mass=heroProbability*spAvg(e.value);
            total+=mass;
            if(e.pdf>0) ++accessible;
            else {
                miss+=mass;
                if(mass>0.) ++unsupported;
                peak=std::max(peak,double(spMax(e.value)));
            }
        }
    }
    std::printf("dotted endpoints %.7g %.7g, accessible %d, unsupported %.0f, max %.9g, lost mass %.6f%%\n",
        dot3(raw,family.lw.wo[0]),dot3(raw,family.lw.wo[3]),accessible,unsupported,peak,100*miss/total);
    check(total>0 && unsupported==0,"positive BSDF outside continuation support");

    // The mixed normals change which directions have proposal mass.
    // Compare *drawn* frequencies to an independent quadrature of the
    // ordinary per-lane PDFs, including directions of zero BSDF value.
    double maxDelta=0.;
    unsigned seed=67890;
    for(int leaf=0;leaf<2;++leaf) for(int h=0;h<NW;++h) {
        const auto w=packet(h);
        ReconMem m=resolve(w,x,eye+family.sk[h]);
        LaneWo& l=m.lw;
        l.nsRaw=raw;
        Scatter v{};
        v.wo=l.wo[0]; v.bsdf=oriented(l,0);
        v.bsdf.leaf=leaf;
        // Model the ray offset between the traced primary and the
        // polished Newton solution. It cannot change the proposal PDF.
        v.wo=unit(v.wo+vec(.0003f,0.f,0.f));
        constexpr int cells=140, phis=320, draws=150000;
        double integral=0.;
        for(int a=0;a<phis;++a) for(int j=0;j<cells;++j) {
            const float z=(j+.5f)/cells, r=std::sqrt(1.f-z*z);
            const float phi=(2.f*PI)*(a+.5f)/phis;
            const V wi=vec(r*std::cos(phi),z,r*std::sin(phi));
            const auto e=evalLanes(v,l,wi,w);
            float p=0.f;
            for(int i=0;i<NW;++i) {
                Bsdf b=v.bsdf;
                float q=dot3(raw,l.wo[i]);
                b.ns=leaf?(q>=0.f?raw:-raw):(q>1.e-4f?raw:up);
                p+=evalBsdfParts(b,l.wo[i],wi).pdf/NW;
            }
            check(std::fabs(p-e.pdf)<2.e-6f*std::max(1.f,p),"direction PDF");
            if(dot3(wi,raw)<-.05f) integral+=p;
        }
        integral*=2.*PI/(cells*phis);
        int count=0;
        for(int i=0;i<draws;++i) {
            unsigned copy=seed;
            V plain,wi;
            const bool ok=sampleWalkBsdf(v,&l,seed,wi);
            sampleBsdf(v.bsdf,v.wo,copy,plain);
            check(copy==seed,"random dimensions");
            if(ok && wi.y>0.f && dot3(wi,raw)<-.05f) ++count;
        }
        maxDelta=std::max(maxDelta,std::fabs(double(count)/draws-integral));
    }
    std::printf("mixture frequency residual %.7g\n",maxDelta);
    check(maxDelta<.006,"sampled mass vs quadrature");
}
