// Host side of the offline renderer: the RGB -> spectrum coefficient table and (below) the CPU workers
// that run the shared integrators of offline.cuh with Embree.
#include "shared.h"
#include "optics.cuh"
#include "spectrum.cuh"
#include <vector>
#include <array>
#include <cmath>

namespace offline {

// Jakob & Hanika (2019) sigmoid polynomials for RGB in [0,1]^3 on a RGB_TABLE_RES^3 lattice, fitted with
// damped Gauss-Newton against the RGB of the spectrum (CIE fit, illuminant E white, see spectrum.cuh).
// Cells are visited in scan order and start from the previous cell's solution (continuation), the first
// of every row from the grey spectrum of equal luminance.
void fitRgbTable(std::vector<float>& table) {
    constexpr int R = RGB_TABLE_RES, N = 120;
    float lambda[N]; V cmf[N];
    for (int i=0;i<N;++i) { lambda[i]=LAMBDA_MIN+(i+.5f)*(LAMBDA_MAX-LAMBDA_MIN)/N; cmf[i]=cieXYZ(lambda[i]); }
    const float dl=(LAMBDA_MAX-LAMBDA_MIN)/N/CIE_Y_INTEGRAL;
    auto rgbOf=[&](const double* c) {
        double x=0,y=0,z=0;
        for (int i=0;i<N;++i) {
            const double t=(lambda[i]-LAMBDA_MIN)/(LAMBDA_MAX-LAMBDA_MIN), p=(c[0]*t+c[1])*t+c[2];
            const double s=.5+p/(2.0*std::sqrt(1.0+p*p));
            x+=s*cmf[i].x; y+=s*cmf[i].y; z+=s*cmf[i].z;
        }
        const V rgb=xyzToRgbE(vec(float(x*dl),float(y*dl),float(z*dl)));
        return std::array<double,3>{rgb.x,rgb.y,rgb.z};
    };
    table.assign(size_t(R)*R*R*3,0.f);
    for (int b=0;b<R;++b) for (int g=0;g<R;++g) {
        double c[3]={0,0,0};
        for (int r=0;r<R;++r) {
            double target[3]={double(r)/(R-1),double(g)/(R-1),double(b)/(R-1)};
            for (double& v : target) v=std::min(.999,std::max(.001,v));
            if (r==0) {
                const double y=.2126*target[0]+.7152*target[1]+.0722*target[2], s=2*y-1;
                c[0]=c[1]=0; c[2]=s/std::sqrt(1-s*s);
            }
            for (int it=0;it<40;++it) {
                const auto f=rgbOf(c);
                double res[3]={f[0]-target[0],f[1]-target[1],f[2]-target[2]};
                if (res[0]*res[0]+res[1]*res[1]+res[2]*res[2]<1e-12) break;
                double J[3][3];
                for (int k=0;k<3;++k) {
                    double cc[3]={c[0],c[1],c[2]}; const double h=1e-4*std::max(1.0,std::abs(c[k]));
                    cc[k]+=h; const auto fh=rgbOf(cc);
                    for (int m=0;m<3;++m) J[m][k]=(fh[m]-f[m])/h;
                }
                // Solve J dx = res (Cramer), damped step
                const double det=J[0][0]*(J[1][1]*J[2][2]-J[1][2]*J[2][1])-J[0][1]*(J[1][0]*J[2][2]-J[1][2]*J[2][0])+J[0][2]*(J[1][0]*J[2][1]-J[1][1]*J[2][0]);
                if (std::abs(det)<1e-15) break;
                double dx[3];
                for (int k=0;k<3;++k) {
                    double M[3][3];
                    for (int m=0;m<3;++m) for (int n=0;n<3;++n) M[m][n]=(n==k)?res[m]:J[m][n];
                    dx[k]=(M[0][0]*(M[1][1]*M[2][2]-M[1][2]*M[2][1])-M[0][1]*(M[1][0]*M[2][2]-M[1][2]*M[2][0])+M[0][2]*(M[1][0]*M[2][1]-M[1][1]*M[2][0]))/det;
                }
                double step=1.0;
                const double before=res[0]*res[0]+res[1]*res[1]+res[2]*res[2];
                for (int ls=0;ls<12;++ls) {
                    double cc[3]={c[0]-step*dx[0],c[1]-step*dx[1],c[2]-step*dx[2]};
                    const auto fn=rgbOf(cc);
                    const double after=(fn[0]-target[0])*(fn[0]-target[0])+(fn[1]-target[1])*(fn[1]-target[1])+(fn[2]-target[2])*(fn[2]-target[2]);
                    if (after<before) { c[0]=cc[0]; c[1]=cc[1]; c[2]=cc[2]; break; }
                    step*=.5;
                }
            }
            float* out=table.data()+3*((size_t(b)*R+g)*R+r);
            for (int k=0;k<3;++k) out[k]=float(std::max(-1e4,std::min(1e4,c[k])));
        }
    }
}

} // namespace offline


// ===================================================================== CPU workers (heterogeneous rendering)
// The same integrator (offline.cuh) runs on CPU threads with Embree; `params` below is the host Params the
// shared headers read. Sums are kept per pixel and merged with the GPU accumulation by sample count, so both
// devices contribute independent samples of the same estimator.
#include "platform.h"
#include <thread>
#include <atomic>
#include <mutex>
#include <string>
#include <stdexcept>

static Params params;
// The CRT declares a global `daylight` (time.h); the shared headers' daylight() is renamed in this unit.
#ifdef daylight
#undef daylight
#endif
#define daylight sgDaylight
#include "scene.cuh"
#include "offline.cuh"
#include "bidir.h"
#undef daylight

namespace offline {

struct CpuScene {
    std::vector<std::vector<Quad>> quads;          // by IAS instance id
    std::vector<std::array<float,3>> offsets;      // section translation (key*16 - origin)
    std::vector<unsigned char> atlas; int atlasW=0, atlasH=0;
    std::vector<unsigned> spec, normal;
    std::vector<Emitter> emitters; std::vector<LightSlot> cells; int lightOrigin[3]{};
    std::vector<F4> env; std::vector<float> envCdf;
    std::vector<float> rgbTable, emitterCdf; std::vector<unsigned> emitterHash; unsigned hashMask=0;
    float camera[32]{}; int width=0, height=0, flags=0;
    OfflineParams settings{};
    std::vector<F4> hdri; int hdriW=0, hdriH=0;     // the GPU's normalised HDRI (same sky on both devices)
    int atlasUvRows=0;                               // block atlas rows per unit v (entity textures below)
    float wavePhase[WAVE_PHASES]{};
};

// ---- Embree (embree4.dll, C API loaded at run time)
struct RTCRay { float org_x,org_y,org_z,tnear,dir_x,dir_y,dir_z,time,tfar; unsigned mask,id,flags; };
struct RTCHit { float Ng_x,Ng_y,Ng_z,u,v; unsigned primID,geomID,instID[1]; };
struct alignas(16) RTCRayHit { RTCRay ray; RTCHit hit; };
struct RTCFilterArgs { int* valid; void* geometryUserPtr; void* context; void* ray; void* hit; unsigned N; };
struct Embree {
    HMODULE dll{};
    void* (*newDevice)(const char*){}; void* (*newScene)(void*){}; void* (*newGeometry)(void*,int){};
    void* (*setNewGeometryBuffer)(void*,int,unsigned,int,size_t,size_t){}; void (*commitGeometry)(void*){};
    void (*attachGeometryByID)(void*,void*,unsigned){}; void (*releaseGeometry)(void*){}; void (*commitScene)(void*){};
    void (*intersect1)(void*,RTCRayHit*,void*){}; void (*setFilter)(void*,void(*)(const RTCFilterArgs*)){};
    void (*setUserData)(void*,void*){}; void (*releaseScene)(void*){}; void (*releaseDevice)(void*){};
    void load(const std::string& dir) {
        if (dll) return;
        LoadLibraryExA((dir+"tbb12.dll").c_str(),nullptr,LOAD_WITH_ALTERED_SEARCH_PATH);
        dll=LoadLibraryExA((dir+"embree4.dll").c_str(),nullptr,LOAD_WITH_ALTERED_SEARCH_PATH);
        if (!dll) throw std::runtime_error("embree4.dll not found next to spectralgi.dll");
        auto get=[&](auto& fn,const char* name) {
            fn=reinterpret_cast<std::remove_reference_t<decltype(fn)>>(reinterpret_cast<void*>(GetProcAddress(dll,name)));
            if (!fn) throw std::runtime_error(std::string("embree4.dll lacks ")+name);
        };
        get(newDevice,"rtcNewDevice"); get(newScene,"rtcNewScene"); get(newGeometry,"rtcNewGeometry");
        get(setNewGeometryBuffer,"rtcSetNewGeometryBuffer"); get(commitGeometry,"rtcCommitGeometry");
        get(attachGeometryByID,"rtcAttachGeometryByID"); get(releaseGeometry,"rtcReleaseGeometry"); get(commitScene,"rtcCommitScene");
        get(intersect1,"rtcIntersect1"); get(setFilter,"rtcSetGeometryIntersectFilterFunction");
        get(setUserData,"rtcSetGeometryUserData"); get(releaseScene,"rtcReleaseScene"); get(releaseDevice,"rtcReleaseDevice");
    }
};
static Embree embree;
static void* embreeDevice{};
static void* embreeScene{};

// the current ray's full length for the filter (foliageTested: segments ending inside a leaf block); filters run on the
// calling thread during rtcIntersect1
static thread_local float rayLimit=1e30f;
struct EmbreeTracer {
    // look: see scene.cuh VIS_LOOK (carried to the filter in the ray's id field)
    Hit closest(V o,V d,float tmax,bool look=false,bool /*sort: GPU only*/=false) const {
        RTCRayHit rh{};
        rayLimit=tmax;
        rh.ray.org_x=o.x; rh.ray.org_y=o.y; rh.ray.org_z=o.z; rh.ray.tnear=.00015f;
        rh.ray.dir_x=d.x; rh.ray.dir_y=d.y; rh.ray.dir_z=d.z; rh.ray.tfar=tmax; rh.ray.mask=0xffffffffu; rh.ray.id=look?1u:0u;
        rh.hit.geomID=0xffffffffu; rh.hit.primID=0xffffffffu; rh.hit.instID[0]=0xffffffffu;
        embree.intersect1(embreeScene,&rh,nullptr);
        if (rh.hit.geomID==0xffffffffu) return {-1.f,0,0,0};
        const unsigned uv=__float2uint_rn(sat(rh.hit.u)*65535.f)|(__float2uint_rn(sat(rh.hit.v)*65535.f)<<16);
        return {rh.ray.tfar,rh.hit.primID,rh.hit.geomID,uv};
    }
};

static CpuScene cpu;
// Alpha-tested cutouts and masked emitters: the same test as __anyhit__trace (foliage light model included).
static void cutoutFilter(const RTCFilterArgs* args) {
    if (args->N!=1 || !args->valid[0]) return;
    const RTCHit* hit=static_cast<const RTCHit*>(args->hit);
    const Quad& q=params.sections[hit->geomID][hit->primID>>1];
    if (kind(q.material)!=4 && !maskedEmitter(q.material)) return;
    const RTCRay* ray=static_cast<const RTCRay*>(args->ray);
    if (kind(q.material)==4 && (q.material&FOLIAGE) && !params.foliageOff && ray->id==0u) {
        const auto& off=cpu.offsets[hit->geomID];
        const V o=vec(ray->org_x-off[0],ray->org_y-off[1],ray->org_z-off[2]), d=vec(ray->dir_x,ray->dir_y,ray->dir_z);
        if (!foliageTested(q,o,d,ray->tfar,rayLimit)) { args->valid[0]=0; return; }
    }
    if ((textureAt(q,hit->primID&1,hit->u,hit->v)>>24)<96) args->valid[0]=0;
}
static std::vector<const Quad*> sectionPointers;
static OfflineParams cpuOffline;
static std::vector<F4> cSum, cSq, cAlb, cNor;
static std::vector<std::thread> workers;
static std::atomic<bool> stopWorkers{false};
static std::atomic<unsigned> nextPass{0};
// A resumed job's CPU passes continue at the count saved with its checkpoint: new seeds (no sample of the first run is
// taken again - that doubled the counts without new information) and the merging radius schedule goes on.
static unsigned passBase=0;
static std::atomic<unsigned> arrived{0};        // path tracing: workers done with the current pass (generation barrier)
static std::mutex readLock;
static std::thread advancedThread;
static std::atomic<unsigned> cpuDrops[4];       // CPU reservoirs that subsampled (MLT light vertices, splats), per job
static V sceneCenter; static float sceneRadius=1.f;

static void buildEmbree(const std::string& dir) {
    embree.load(dir);
    if (!embreeDevice) embreeDevice=embree.newDevice(nullptr);
    if (embreeScene) { embree.releaseScene(embreeScene); embreeScene=nullptr; }
    embreeScene=embree.newScene(embreeDevice);
    for (size_t g=0; g<cpu.quads.size(); ++g) {
        const auto& qs=cpu.quads[g];
        void* geom=embree.newGeometry(embreeDevice,0);                     // RTC_GEOMETRY_TYPE_TRIANGLE
        auto* v=static_cast<float*>(embree.setNewGeometryBuffer(geom,1,0,0x9003,12,qs.size()*4));   // VERTEX, FLOAT3
        auto* idx=static_cast<unsigned*>(embree.setNewGeometryBuffer(geom,0,0,0x5003,12,qs.size()*2)); // INDEX, UINT3
        const auto off=cpu.offsets[g];
        for (size_t q=0;q<qs.size();++q) {
            for (int k=0;k<4;++k) { v[12*q+3*k]=qs[q].v[k].x+off[0]; v[12*q+3*k+1]=qs[q].v[k].y+off[1]; v[12*q+3*k+2]=qs[q].v[k].z+off[2]; }
            const unsigned i=unsigned(q)*4;
            const unsigned tri[6]={i,i+1,i+2,i,i+2,i+3};
            std::memcpy(idx+6*q,tri,sizeof(tri));
        }
        embree.setFilter(geom,&cutoutFilter);
        embree.commitGeometry(geom);
        embree.attachGeometryByID(embreeScene,geom,unsigned(g));
        embree.releaseGeometry(geom);
    }
    embree.commitScene(embreeScene);
}

static void worker(unsigned id,unsigned threads) {
    const int w=cpu.width, h=cpu.height;
    while (!stopWorkers.load()) {
        const unsigned pass=nextPass.load();
        for (int row=int(id); row<h && !stopWorkers.load(); row+=int(threads)) {
            for (int x=0;x<w;++x) {
                const int at=row*w+x;
                unsigned seed=hash32(unsigned(at)*0x9e3779b9u^hash32((cpuOffline.seed^0xc0ffee11u)*0x85ebca6bu+pass));
                float fx=random01(seed)-.5f, fy=random01(seed)-.5f;
                if (cpuOffline.filterRadius>.5f) {
                    const float sigma=.5f*cpuOffline.filterRadius;
                    for (int r=0;r<16;++r) {
                        const float a=sqrtf(-2.f*logf(fmaxf(1.f-random01(seed),1e-12f)))*sigma, phi=2.f*PI*random01(seed);
                        fx=a*cosf(phi); fy=a*sinf(phi);
                        if (fx*fx+fy*fy<=cpuOffline.filterRadius*cpuOffline.filterRadius) break;
                    }
                }
                const V dir=rayDirection(params.camera,x+.5f+cpuOffline.filmShift[0]+fx,row+.5f+cpuOffline.filmShift[1]+fy);
                const Media medium={cameraMediumOf(),0u};
                OfflineAov aov{gray(0.f),gray(0.f),gray(0.f),false,gray(0.f),1.f};
                V c=finite3(offlineSample(EmbreeTracer{},cameraOrigin(),dir,medium,seed,&aov));
                if (cpuOffline.clampRadiance>0.f && !cpuOffline.strict) { const float m=maximum(c); if (m>cpuOffline.clampRadiance) c=c*(cpuOffline.clampRadiance/m); }
                std::lock_guard<std::mutex> guard(readLock);
                F4& s=cSum[at]; s.x+=c.x; s.y+=c.y; s.z+=c.z; s.w+=1.f;
                F4& q=cSq[at]; q.x+=c.x*c.x; q.y+=c.y*c.y; q.z+=c.z*c.z; q.w+=1.f;
                F4& a=cAlb[at]; F4& n=cNor[at];
                if (aov.valid) { a.x+=aov.albedo.x; a.y+=aov.albedo.y; a.z+=aov.albedo.z; n.x+=aov.normal.x; n.y+=aov.normal.y; n.z+=aov.normal.z; }
                a.w+=1.f; n.w+=1.f;
            }
        }
        // Generation barrier: the pass counter advances only when EVERY worker has finished its rows of this pass
        // (the last one to arrive advances it), so "N passes" means N samples in every pixel.
        if (stopWorkers.load()) break;
        if (arrived.fetch_add(1)+1==threads) { arrived.store(0); nextPass.fetch_add(1); }
        else while (nextPass.load()==pass && !stopWorkers.load()) std::this_thread::yield();
    }
}

// First non-specular surface (albedo, normal) per pixel for the denoisers (BPT/VCM/PPM/SPPM/MLT runs).
static void aovPass(int threads) {
    const int W=cpu.width, H=cpu.height;
    bidir::parallel(threads,[&](int t) {
        for (int y=t;y<H;y+=threads) for (int x=0;x<W;++x) {
            bidir::Rng rng{hash32(unsigned(y*W+x)*0x9e3779b9u^0xa0761d65u)};
            bidir::State st{};
            st.o=read3(params.camera); st.d=rayDirectionSized(params.camera,x+.5f+cpuOffline.filmShift[0],y+.5f+cpuOffline.filmShift[1],W,H);
            st.w=sampleWavelengths(.5f); st.media={cameraMediumOf(),0u};
            st.len=1; st.finite=true; st.beta=sp(1.f); st.look=true;
            bidir::Hitinfo hi;
            for (int k=0;k<32;++k) {
                const bidir::Event ev=bidir::advance(EmbreeTracer{},st,rng,hi);
                if (ev==bidir::ESCAPE || ev==bidir::DEAD) break;
                if (ev==bidir::SPECULAR) { st.carry=0.f; bidir::NoSplit ns; if (!bidir::specularEvent(st,hi,rng,ns)) break; continue; }
                if (hi.medium) { st.o=hi.p; st.carry=0.f; continue; }
                const Bsdf& m=hi.sc.bsdf;
                const V a=m.diffuse+specularAlbedo(m.f0,sqrtf(m.alpha),fabsf(dot3(m.ns,hi.sc.wo)));
                F4& al=cAlb[size_t(y)*W+x]; F4& no=cNor[size_t(y)*W+x];
                al={a.x,a.y,a.z,1.f}; no={m.ns.x,m.ns.y,m.ns.z,1.f};
                break;
            }
        }
    });
}

// Publishes an estimate (rgb per pixel) as `count` samples (the accumulation the queue reads). The noise statistics
// (sum of squares, sum, number of independent estimates) come from the integrator: per-iteration estimates for SPPM,
// per-chain estimates for MLT (the published image itself is not an average of independent samples).
// (Moments: Q = n (mean^2 + (n-1) V) of n independent estimates per channel, so the queue's per-channel formula
// (Q/n - mean^2) / (n-1) gives back V, the variance of the published mean.)
static void publish(const std::vector<V>& estimate,float count,const std::vector<V>& variance,float n) {
    std::lock_guard<std::mutex> guard(readLock);
    for (size_t i=0;i<estimate.size();++i) {
        const V c=finite3(estimate[i]), v=finite3(variance[i]);
        const V q=(c*c+v*(n-1.f))*n;
        cSum[i]={c.x*count,c.y*count,c.z*count,count};
        cSq[i]={q.x,q.y,q.z,n};
    }
}

static void advancedDriver(int threads) {
    bidir::Camera cam; cam.init();
    const bidir::Lights L=bidir::makeLights(sceneCenter,sceneRadius);
    const int W=cpu.width, H=cpu.height, pixels=W*H;
    aovPass(threads);
    { std::lock_guard<std::mutex> guard(readLock);
      for (auto& a : cAlb) if (a.w>0) a.w=1.f;
      for (auto& n : cNor) if (n.w>0) n.w=1.f; }
    const int mode=cpuOffline.integrator;
    const unsigned seed=hash32(cpuOffline.seed*0x9e3779b9u+0x7f4a7c15u);
    const int first=int(nextPass.load());          // 0, or the passes of the run a checkpoint was saved from
    if (mode==2 || mode==3 || mode==4) {
        std::vector<V> img;
        for (int it=first; !stopWorkers.load(); ++it) {
            bidir::vcmIteration(EmbreeTracer{},L,cam,mode-2,it,hash32(seed+unsigned(it)),threads,img,stopWorkers);
            if (stopWorkers.load()) break;
            std::lock_guard<std::mutex> guard(readLock);
            for (int i=0;i<pixels;++i) {
                const V c=finite3(img[i]);
                F4& s=cSum[i]; s.x+=c.x; s.y+=c.y; s.z+=c.z; s.w+=1.f;
                F4& q=cSq[i]; q.x+=c.x*c.x; q.y+=c.y*c.y; q.z+=c.z*c.z; q.w+=1.f;
            }
            nextPass.fetch_add(1);
        }
    } else if (mode==5) {
        std::vector<bidir::SppmPixel> px(static_cast<size_t>(pixels));
        long long emitted=0;
        std::vector<V> est(static_cast<size_t>(pixels));
        for (int it=0; !stopWorkers.load(); ++it) {
            bidir::sppmIteration(EmbreeTracer{},L,cam,it,hash32(seed+unsigned(it)*7919u),threads,px,emitted,stopWorkers);
            if (stopWorkers.load()) break;
            const float n=float(it+1);
            std::vector<V> var(static_cast<size_t>(pixels));
            for (int i=0;i<pixels;++i) {
                const bidir::SppmPixel& p=px[i];
                const V indirect=p.r2>0.f && emitted>0?p.tau*(1.f/(float(emitted)*PI*p.r2)):gray(0.f);
                est[i]=p.direct*(1.f/n)+indirect;
                float v[3];
                for (int c=0;c<3;++c) v[c]=n>1.f?float(std::max(0.0,p.inst2[c]/n-(p.inst[c]/n)*(p.inst[c]/n))/(n-1.0)):0.f;
                var[i]=vec(v[0],v[1],v[2]);
            }
            publish(est,n,var,n);
            nextPass.fetch_add(1);
        }
    } else if (mode==6) {
        // PSSMLT over BPT: bootstrap b = E[f], one chain per thread started in proportion to f.
        const int boot=std::max(20000,std::min(pixels,400000));
        std::vector<float> f(static_cast<size_t>(boot));
        bidir::parallel(threads,[&](int t) {
            bidir::SplatList<bidir::MLT_SPLATS> out;
            for (int i=t;i<boot && !stopWorkers.load();i+=threads) {
                bidir::Primary ps; ps.rng.s=hash32(seed^unsigned(i)*0x85ebca6bu); ps.largeProb=cpuOffline.largeStep;
                ps.start(true);
                f[i]=bidir::mltEvaluate(EmbreeTracer{},L,cam,ps,out);
            }
        });
        // Normalisation b = E[f] keeps being estimated from every large step (independent uniform samples), so its
        // error vanishes with the run instead of staying at the bootstrap's. A zero bootstrap is not the end: chains
        // with f = 0 accept the first non-zero proposal and the large steps find the light.
        // Target cap (bidir::mltTarget) from the even bootstrap samples; the odd ones estimate b' and seed the chains.
        {
            std::vector<float> even;
            for (int i=0;i<boot;i+=2) if (f[size_t(i)]>0.f && std::isfinite(f[size_t(i)])) even.push_back(f[size_t(i)]);
            cpuOffline.mltCap=0.f;
            if (even.size()>=200) {
                const size_t k=size_t(.99*double(even.size()));
                std::nth_element(even.begin(),even.begin()+std::ptrdiff_t(k),even.end());
                cpuOffline.mltCap=4.f*even[k];
            }
        }
        double bootTotal=0, bootSq=0; int bootUsed=0;
        for (int i=0;i<boot;++i) {
            double x=std::isfinite(f[size_t(i)])?std::max(0.f,f[size_t(i)]):0.f;
            if (cpuOffline.mltCap>0.f) x=std::min(x,double(cpuOffline.mltCap));
            if (i&1) { bootTotal+=x; bootSq+=x*x; ++bootUsed; f[size_t(i)]=float(x); } else f[size_t(i)]=0.f;
        }
        std::vector<double> cdf(static_cast<size_t>(boot));
        double acc=0; for (int i=0;i<boot;++i) { acc+=f[i]; cdf[i]=bootTotal>0?acc/bootTotal:double(i+1)/boot; }
        const int chains=threads;
        struct Chain { std::mutex lock; std::vector<V> img; long long mutations=0; double largeSum=0, largeSq=0; long long largeCount=0; };
        std::vector<Chain> state(static_cast<size_t>(chains));
        for (auto& ch : state) ch.img.assign(size_t(pixels),gray(0.f));
        std::vector<V> est(static_cast<size_t>(pixels));
        std::vector<std::thread> pool;
        for (int c=0;c<chains;++c) pool.emplace_back([&,c] {
            bidir::Rng pick{hash32(seed^0xb5297a4du^unsigned(c)*0x68e31da4u)};
            const double r=(c+pick.next())/chains;
            const int start=int(std::lower_bound(cdf.begin(),cdf.end(),r)-cdf.begin());
            bidir::Primary ps; ps.rng.s=hash32(seed^unsigned(std::min(start,boot-1))*0x85ebca6bu); ps.largeProb=cpuOffline.largeStep;
            ps.start(true);
            bidir::SplatList<bidir::MLT_SPLATS> cur, prop;
            float fc=bidir::mltTarget(bidir::mltEvaluate(EmbreeTracer{},L,cam,ps,cur));
            ps.accept();
            bidir::Rng chainRng{hash32(seed*0x27d4eb2fu+unsigned(c))};
            ps.rng.s=chainRng.seed();
            Chain& ch=state[size_t(c)];
            while (!stopWorkers.load()) {
                std::this_thread::yield();                       // let a waiting publisher take the lock
                // one batch under the chain's lock: the publisher always sees a coherent (image, counts) pair
                std::lock_guard<std::mutex> guard(ch.lock);
                std::vector<V>& img=ch.img;
                for (int k=0;k<4096;++k) {
                    const bool large=chainRng.next()<cpuOffline.largeStep;
                    ps.start(large);
                    const float fp=bidir::mltTarget(bidir::mltEvaluate(EmbreeTracer{},L,cam,ps,prop));
                    if (prop.subsampled) cpuDrops[2]+=unsigned(prop.subsampled);
                    if (prop.subsampledVertices) cpuDrops[0]+=unsigned(prop.subsampledVertices);
                    if (large) { const double x=std::isfinite(fp)?std::max(0.f,fp):0.f; ch.largeSum+=x; ch.largeSq+=x*x; ++ch.largeCount; }
                    const float a=fc>0.f?fminf(1.f,fp/fc):1.f;
                    if (fp>0.f) for (int q=0;q<prop.n;++q) { const auto& s=prop.s[q]; const V c=s.rgb*(a/fp); bidir::filteredSplat(s.x,s.y,W,H,[&](int i,int j,float wgt) { img[size_t(j)*W+i]=img[size_t(j)*W+i]+c*wgt; }); }
                    if (fc>0.f) for (int q=0;q<cur.n;++q) { const auto& s=cur.s[q]; const V c=s.rgb*((1.f-a)/fc); bidir::filteredSplat(s.x,s.y,W,H,[&](int i,int j,float wgt) { img[size_t(j)*W+i]=img[size_t(j)*W+i]+c*wgt; }); }
                    if (chainRng.next()<a) { fc=fp; cur=prop; ps.accept(); } else ps.reject();
                }
                ch.mutations+=4096;
            }
        });
        // publish once per second: I_j = A * b / M * sum_j (A: film area incl. the filter margin), b from the
        // bootstrap and all large steps so far. Noise: the chains' estimates e_c = A b / M_c img_c weighted by their
        // mutation counts M_c (the published mean is exactly that weighted mean; chain variance ~ 1/M_c), plus the
        // relative variance of b, which every chain shares and their spread cannot show.
        const double area=cam.filmArea();
        while (!stopWorkers.load()) {
            std::this_thread::sleep_for(std::chrono::milliseconds(1000));
            std::vector<V> sum(static_cast<size_t>(pixels),gray(0.f));
            long long m=0, largeCount=0; double largeSum=0, largeSq=0; int active=0;
            std::vector<std::vector<V>> snap(static_cast<size_t>(chains));
            std::vector<long long> mc(static_cast<size_t>(chains));
            for (int c=0;c<chains;++c) {
                std::lock_guard<std::mutex> guard(state[size_t(c)].lock);
                snap[size_t(c)]=state[size_t(c)].img; mc[size_t(c)]=state[size_t(c)].mutations;
                largeSum+=state[size_t(c)].largeSum; largeSq+=state[size_t(c)].largeSq; largeCount+=state[size_t(c)].largeCount;
            }
            for (long long v : mc) { m+=v; active+=v>0; }
            if (m<=0) continue;
            const double nb=double(bootUsed+largeCount), b=(bootTotal+largeSum)/nb;
            const double relVarB=b>0?std::max(0.0,(bootSq+largeSq)/nb-b*b)/(nb*b*b):0.0;
            const float scale=float(area*b/double(m));
            for (int c=0;c<chains;++c) if (mc[size_t(c)]>0) for (int i=0;i<pixels;++i) sum[size_t(i)]=sum[size_t(i)]+snap[size_t(c)][size_t(i)];
            for (int i=0;i<pixels;++i) est[size_t(i)]=sum[size_t(i)]*scale;
            std::vector<V> var(static_cast<size_t>(pixels),gray(0.f));
            if (active>1) for (int c=0;c<chains;++c) {
                if (mc[size_t(c)]<=0) continue;
                const double cs=area*b/double(mc[size_t(c)]), wc=double(mc[size_t(c)])/double(m);
                for (int i=0;i<pixels;++i) {
                    const V d=snap[size_t(c)][size_t(i)]*float(cs)-est[size_t(i)];
                    var[size_t(i)]=var[size_t(i)]+d*d*float(wc/double(active-1));
                }
            }
            for (int i=0;i<pixels;++i) var[size_t(i)]=var[size_t(i)]+est[size_t(i)]*est[size_t(i)]*float(relVarB);
            const float perPixel=float(std::max(1ll,m/std::max(1,pixels)));       // unit: mutations per pixel
            publish(est,perPixel,var,float(std::max(1,active)));
            nextPass.store(unsigned(perPixel));
        }
        for (auto& th : pool) th.join();
    }
}

void cpuStop() {
    stopWorkers=true;
    for (auto& t : workers) if (t.joinable()) t.join();
    workers.clear();
    if (advancedThread.joinable()) advancedThread.join();
}

int cpuPasses() { return int(nextPass.load()); }
void cpuResumeAt(unsigned passes) { passBase=passes; }
void cpuOverflow(unsigned* out) { for (int k=0;k<4;++k) out[k]=cpuDrops[k].load(); }
size_t vertexBytes() { return sizeof(bidir::Vertex); }
size_t visibleBytes() { return sizeof(bidir::VisiblePoint); }
size_t splatListBytes() { return sizeof(bidir::SplatList<bidir::MLT_SPLATS>); }

void cpuStart(CpuScene&& scene,int threads,const std::string& dir) {
    cpuStop();
    cpu=std::move(scene);
    sectionPointers.resize(cpu.quads.size());
    for (size_t i=0;i<cpu.quads.size();++i) sectionPointers[i]=cpu.quads[i].data();
    params=Params{};
    params.sections=sectionPointers.data();
    params.atlas=cpu.atlas.data(); params.atlasWidth=cpu.atlasW; params.atlasHeight=cpu.atlasH;
    params.specAtlas=cpu.spec.empty()?nullptr:cpu.spec.data(); params.normalAtlas=cpu.normal.empty()?nullptr:cpu.normal.data();
    params.emitters=cpu.emitters.data(); params.emitterCount=int(cpu.emitters.size());
    params.lightCells=cpu.cells.empty()?nullptr:cpu.cells.data();
    std::copy(cpu.lightOrigin,cpu.lightOrigin+3,params.lightOrigin);
    params.env=cpu.env.data(); params.envCdf=cpu.envCdf.data();
    if (cpu.hdriW>0 && !cpu.hdri.empty()) { params.hdri=cpu.hdri.data(); params.hdriWidth=cpu.hdriW; params.hdriHeight=cpu.hdriH; }
    params.atlasUvHeight=cpu.atlasUvRows;
    std::copy(cpu.wavePhase,cpu.wavePhase+WAVE_PHASES,params.wavePhase); params.foliageOff=std::getenv("SPECTRALGI_FOLIAGE") && std::getenv("SPECTRALGI_FOLIAGE")[0]=='0' ? 1 : 0;
    params.leafOff=std::getenv("SPECTRALGI_LEAF") && std::getenv("SPECTRALGI_LEAF")[0]=='0' ? 1 : 0;
    params.width=cpu.width; params.height=cpu.height; params.flags=cpu.flags; params.bounces=12;
    std::copy(cpu.camera,cpu.camera+32,params.camera); std::copy(cpu.camera,cpu.camera+32,params.previous);
    params.scene=1;
    cpuOffline=cpu.settings;
    cpuOffline.rgbTable=cpu.rgbTable.data();
    cpuOffline.emitterCdf=cpu.emitterCdf.empty()?nullptr:cpu.emitterCdf.data();
    cpuOffline.emitterHash=cpu.emitterHash.empty()?nullptr:cpu.emitterHash.data();
    cpuOffline.hashMask=cpu.hashMask;
    // device-side state of the GPU job never reaches the workers (they run unguided, uncapped)
    cpuOffline.guide=0; cpuOffline.guideTrain=0; cpuOffline.ptImage=0; cpuOffline.candidate=-1; cpuOffline.mltCap=0.f;
    cpuOffline.guideKeys=nullptr; cpuOffline.guideAccP=nullptr; cpuOffline.guideAccC=cpuOffline.guideAccL=cpuOffline.guideProbC=cpuOffline.guideProbL=nullptr;
    cpuOffline.guideAlphaC=cpuOffline.guideAlphaL=cpuOffline.guideImp=nullptr; cpuOffline.guideMask=0;
    cpuOffline.discAcc=nullptr; cpuOffline.discProb=nullptr; cpuOffline.discAlpha=1.f;
    cpuOffline.candStats=nullptr; cpuOffline.techStats=nullptr;
    cpuOffline.causticHead=cpuOffline.causticNext=cpuOffline.causticCount=nullptr; cpuOffline.causticHead2=cpuOffline.causticNext2=nullptr; cpuOffline.ptCaustics=0; cpuOffline.causticOwned=0; cpuOffline.tileRel=nullptr; cpuOffline.causticMedium=cpuOffline.causticMediumCount=nullptr; cpuOffline.causticMediumCapacity=0; cpuOffline.mediumHead=nullptr; cpuOffline.mediumRadius=0.f;
    // Adaptive is a GPU driver; CPU workers of such a job add unguided path-tracing samples (unbiased; merged by count)
    if (cpuOffline.integrator==7) cpuOffline.integrator=0;
    params.offline=&cpuOffline;
    const size_t pixels=size_t(cpu.width)*cpu.height;
    cSum.assign(pixels,F4{}); cSq.assign(pixels,F4{}); cAlb.assign(pixels,F4{}); cNor.assign(pixels,F4{});
    buildEmbree(dir);
    // Scene bounds: the disc that infinite lights (sun, sky) emit from in BPT / VCM / SPPM / MLT.
    V lo=gray(1e30f), hi=gray(-1e30f);
    for (size_t g=0; g<cpu.quads.size(); ++g) for (const Quad& q : cpu.quads[g]) for (int k=0;k<4;++k) {
        const V p=vec(q.v[k].x+cpu.offsets[g][0],q.v[k].y+cpu.offsets[g][1],q.v[k].z+cpu.offsets[g][2]);
        lo=vec(fminf(lo.x,p.x),fminf(lo.y,p.y),fminf(lo.z,p.z)); hi=vec(fmaxf(hi.x,p.x),fmaxf(hi.y,p.y),fmaxf(hi.z,p.z));
    }
    if (lo.x>hi.x) { lo=gray(-1.f); hi=gray(1.f); }
    sceneCenter=(lo+hi)*.5f; sceneRadius=fmaxf(1.f,.5f*sqrtf(dot3(hi-lo,hi-lo))*1.01f);
    stopWorkers=false; nextPass=passBase; arrived=0; passBase=0;
    for (auto& d : cpuDrops) d=0;                   // counts describe this job only
    const unsigned n=unsigned(std::max(1,threads));
    if (cpuOffline.integrator>=2) advancedThread=std::thread(advancedDriver,int(n));
    else for (unsigned i=0;i<n;++i) workers.emplace_back(worker,i,n);
}

// ---------------------------------------------------------------- Light look for photos / cinema frames (CPU)
void lookBloomWeightsHost(float bloom,float* eta) { lookBloomWeights(bloom,eta); }

// rgb: w x h linear radiance (3 floats per pixel). out: display-relative linear colour at `exposure` with the light look
// of the real-time display (post.cu): night look of dim pixels, bloom of the light above the threshold (same pyramid).
void lookImage(const float* rgb,int w,int h,float exposure,float bloom,float night,float* out) {
    const size_t n=size_t(w)*h;
    std::vector<V> d(n);
    // metered mean luminance as in real time (centre-weighted histogram, robust mean of the 45..97th percentile)
    unsigned bins[EXPOSURE_SLOTS]{};
    for (int y=0;y<h;++y) for (int x=0;x<w;++x) {
        const float* p=rgb+3*(size_t(y)*w+x);
        const float Y=luminance(vec(std::isfinite(p[0])?p[0]:0.f,std::isfinite(p[1])?p[1]:0.f,std::isfinite(p[2])?p[2]:0.f));
        const float cx=(x+.5f)/w-.5f, cy=(y+.5f)/h-.5f;
        bins[exposureBin(std::log2(std::max(Y,1e-12f)))]+=cx*cx+cy*cy<.09f?2u:1u;
    }
    float average=0, bright=0;
    const float scene=exposureMean(bins,average,bright) ? lookNightScene(std::exp2(average),night) : 0.f;
    for (size_t i=0;i<n;++i) {
        const float* p=rgb+3*i;
        const V c=vec(std::isfinite(p[0])?std::max(p[0],0.f):0.f,std::isfinite(p[1])?std::max(p[1],0.f):0.f,
                      std::isfinite(p[2])?std::max(p[2],0.f):0.f);
        d[i]=lookNight(c*exposure,scene);
    }
    if (bloom>0) {
        // Bloom pyramid (post.cu bloomSource / bloomDown / bloomUp); the source is the unmodified exposed colour.
        auto bilinear=[](const std::vector<V>& img,int iw,int ih,float fx,float fy) {
            fx=clampf(fx,0.f,iw-1.f); fy=clampf(fy,0.f,ih-1.f);
            const int x0=int(fx), y0=int(fy), x1=std::min(x0+1,iw-1), y1=std::min(y0+1,ih-1);
            const float ax=fx-x0, ay=fy-y0;
            return mix3(mix3(img[size_t(y0)*iw+x0],img[size_t(y0)*iw+x1],ax),mix3(img[size_t(y1)*iw+x0],img[size_t(y1)*iw+x1],ax),ay);
        };
        auto exposed=[&](int x,int y) {
            const float* p=rgb+3*(size_t(y)*w+x);
            return vec(std::isfinite(p[0])?std::max(p[0],0.f):0.f,std::isfinite(p[1])?std::max(p[1],0.f):0.f,
                       std::isfinite(p[2])?std::max(p[2],0.f):0.f)*exposure;
        };
        std::vector<V> level[LOOK_LEVELS], sum[LOOK_LEVELS];
        int dw[LOOK_LEVELS], dh[LOOK_LEVELS];
        for (int k=0;k<LOOK_LEVELS;++k) {
            dw[k]=std::max(1,((k ? dw[k-1] : w)+1)/2); dh[k]=std::max(1,((k ? dh[k-1] : h)+1)/2);
            level[k].assign(size_t(dw[k])*dh[k],gray(0.f));
        }
        for (int y=0;y<dh[0];++y) for (int x=0;x<dw[0];++x) {
            V s=gray(0.f);
            for (int k=0;k<4;++k) s=s+lookExcess(exposed(std::min(w-1,2*x+(k&1)),std::min(h-1,2*y+(k>>1))));
            level[0][size_t(y)*dw[0]+x]=s*.25f;
        }
        for (int k=1;k<LOOK_LEVELS;++k)
            for (int y=0;y<dh[k];++y) for (int x=0;x<dw[k];++x) {
                const float cx=2.f*x+.5f, cy=2.f*y+.5f;
                const auto& src=level[k-1];
                level[k][size_t(y)*dw[k]+x]=(bilinear(src,dw[k-1],dh[k-1],cx-1,cy-1)+bilinear(src,dw[k-1],dh[k-1],cx+1,cy-1)+
                                             bilinear(src,dw[k-1],dh[k-1],cx-1,cy+1)+bilinear(src,dw[k-1],dh[k-1],cx+1,cy+1))*.25f;
            }
        float eta[LOOK_LEVELS];
        lookBloomWeights(bloom,eta);
        for (int k=LOOK_LEVELS-1;k>=0;--k) {
            sum[k].assign(size_t(dw[k])*dh[k],gray(0.f));
            for (int y=0;y<dh[k];++y) for (int x=0;x<dw[k];++x) {
                V v=level[k][size_t(y)*dw[k]+x]*eta[k];
                if (k+1<LOOK_LEVELS) {
                    const float fx=(x+.5f)*.5f-.5f, fy=(y+.5f)*.5f-.5f;
                    V u=gray(0.f);
                    for (int j=-1;j<=1;++j) for (int i=-1;i<=1;++i)
                        u=u+bilinear(sum[k+1],dw[k+1],dh[k+1],fx+i*.5f,fy+j*.5f)*((i?1.f:2.f)*(j?1.f:2.f));
                    v=v+u*(1.f/16.f);
                }
                sum[k][size_t(y)*dw[k]+x]=v;
            }
        }
        for (int y=0;y<h;++y) for (int x=0;x<w;++x)
            d[size_t(y)*w+x]=d[size_t(y)*w+x]+bilinear(sum[0],dw[0],dh[0],(x+.5f)*.5f-.5f,(y+.5f)*.5f-.5f);
    }
    for (size_t i=0;i<n;++i) { out[3*i]=d[i].x; out[3*i+1]=d[i].y; out[3*i+2]=d[i].z; }
}

// Adds the CPU accumulation (sums and sample counts) to the caller's buffers (float4 per pixel).
void cpuRead(float* sum,float* sumSq,float* albedo,float* normal) {
    std::lock_guard<std::mutex> guard(readLock);
    const size_t pixels=cSum.size();
    auto add=[&](float* dst,const std::vector<F4>& src) {
        if (!dst) return;
        for (size_t i=0;i<pixels;++i) { dst[4*i]+=src[i].x; dst[4*i+1]+=src[i].y; dst[4*i+2]+=src[i].z; dst[4*i+3]+=src[i].w; }
    };
    add(sum,cSum); add(sumSq,cSq); add(albedo,cAlb); add(normal,cNor);
}

} // namespace offline
