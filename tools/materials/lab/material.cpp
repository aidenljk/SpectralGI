// Use the renderer's host versions of the device headers. No OptiX, driver or game.
#include "graphics_archive.h"
#include "reflectance_fit.h"
#include "meter.cuh"
static Params params;
#include "scene.cuh"
#include "offline.cuh"

#include <jni.h>
#include <array>
#include <atomic>
#include <cstring>
#include <future>
#include <mutex>

namespace {
std::atomic<unsigned> epoch{0}; // cancel stale full-resolution work between scan lines
constexpr int Samples=471; // 360..830 nm inclusive
constexpr int Controls=12;
constexpr int Bands=Samples+NW-1;
using Setup=std::array<float,Controls>;
using Spectrum=std::array<float,Samples>;

void require(bool ok) {
    if(!ok) throw std::invalid_argument("Invalid material test parameters");
}

void validate(const Setup& input) {
    for(float v:input) require(std::isfinite(v));
    float id=input[0];
    require(id==floorf(id) && ((id>=0 && id<=31) || (id>=230 && id<=237)));
    for(int i=1;i<=7;i++) require(input[i]>=0 && input[i]<=1);
    require(input[4]>=.045f && input[6]*input[7]==0.f);
    require(fabsf(input[8])<=180 && fabsf(input[9])<=85);
    require(input[10]==0 || input[10]==1);
    require(input[11]>=0 && input[11]<=1);
}

V axis(float azimuth,float altitude) {
    const float a=azimuth*(PI/180.f), h=altitude*(PI/180.f);
    return vec(sinf(a)*cosf(h),sinf(h),cosf(a)*cosf(h));
}

struct Lamp {
    V direction;
    Spectrum power{};
    std::array<V,Bands> weights{};

    Lamp(V wi,float intensity):direction(wi) {
        if(intensity==0.f) return;
        const EmitterSite site{vec(8,64,8)+wi*4.f,-wi};
        for(int j=0;j<Samples;j+=NW) {
            Wavelengths w{};
            for(int i=0;i<NW;i++) w.l[i]=360.f+min(j+i,Samples-1);
            const auto spd=sourceSpectrum(gray(1.f),w,wi,LampSource,site);
            for(int i=0;i<NW && j+i<Samples;i++) power[j+i]=intensity*spd.v[i];
        }
    }
};

struct Studio {
    const Setup& c;
    std::array<Lamp,3> lamps;
    std::array<Wavelengths,(Bands+NW-1)/NW> packets{};
    int count;

    // Full sweeps use every integer wavelength. For previews place the
    // knots by lamp power and absolute detector sensitivity. For smooth f,
    // cubic interpolation error scales as h^4. Minimizing the integral
    // of sensitivity / density^4 at fixed knot count suggests the fifth
    // root. A small floor keeps support even in dark intervals.
    Studio(const Setup& c,const float* observer,int count):c(c),lamps{
        Lamp(axis(c[8],c[9]),2.65f),
        Lamp(axis(105.f,18.f),1.72f*c[11]),
        Lamp(axis(24.f,-47.f),.65f*c[11])},count(count) {
        std::array<double,Samples> sensor{},cdf{},nodes{};
        for(int j=0;j<Samples;j++) {
            double light=0;
            for(const Lamp& lamp:lamps) light+=lamp.power[j];
            for(int k=0;k<3;k++) sensor[j]+=light*std::abs(observer[3*j+k]);
        }
        const double peak=*std::max_element(sensor.begin(),sensor.end());
        if(count>1 && count!=Samples && peak>0.) {
            for(int j=1;j<Samples;j++)
                cdf[j]=cdf[j-1]+0.02+std::pow((sensor[j-1]+sensor[j])/(2*peak),0.2);
        }
        for(int k=0;k<count;k++) {
            double x=count==1?190.:double(k)*(Samples-1)/(count-1);
            if(cdf.back()>0. && k>0 && k<count-1) {
                const double target=cdf.back()*k/(count-1);
                const int j=int(std::lower_bound(cdf.begin(),cdf.end(),target)-cdf.begin());
                x=(j-1)+(target-cdf[j-1])/(cdf[j]-cdf[j-1]);
            }
            const float lambda=float(360.+x);
            packets[k/NW].l[k%NW]=lambda;
            packets[k/NW].pdf[k%NW]=1.f;
            nodes[k]=lambda-360.f;
        }
        // Integrate the interpolation basis against the entire 1 nm lamp
        // and observer once. Use two nodes near edges and abrupt changes
        // in spacing, where a cubic stencil would be poorly conditioned.
        for(Lamp& lamp:lamps) {
            std::array<std::array<double,3>,Samples> weights{};
            int cell=0;
            for(int j=0;j<Samples;j++) {
                const double power=lamp.power[j]*(j==0 || j==Samples-1?.5:1.);
                while(cell+2<count && j>nodes[cell+1]) ++cell;
                int lo=cell,hi=std::min(count-1,cell+1);
                if(cell>0 && cell+2<count) {
                    double a=nodes[cell]-nodes[cell-1],b=nodes[cell+1]-nodes[cell],d=nodes[cell+2]-nodes[cell+1];
                    if(std::max({a,b,d})<4*std::min({a,b,d})) { --lo;++hi; }
                }
                for(int k=lo;k<=hi;++k) {
                    double factor=power;
                    for(int m=lo;m<=hi;m++) if(k!=m) factor*=(j-nodes[m])/(nodes[k]-nodes[m]);
                    for(int c=0;c<3;c++) weights[k][c]+=factor*observer[3*j+c];
                }
            }
            for(int k=0;k<count;k++)
                lamp.weights[k]=vec(float(weights[k][0]),float(weights[k][1]),float(weights[k][2]));
        }
        for(int k=count;k%NW;k++) {
            packets[k/NW].l[k%NW]=830.f;
            packets[k/NW].pdf[k%NW]=1.f;
        }
    }

    // Coverage at the silhouette. One shading point at the centroid of
    // the visible subpixels keeps the image and the probe in agreement.
    static float coverage(float& a,float& b,int size) {
        const float radius=.94f;
        const float d=sqrtf(a*a+b*b),delta=1.415f/size;
        if(d<=radius-delta) return 1.f;
        if(d>=radius+delta) return 0.f;
        int n=0;
        float sumX=0,sumY=0;
        for(int i=0;i<8;i++) for(int j=0;j<8;j++) {
            const float x=a+(2*i-7)*(.125f/size),y=b+(2*j-7)*(.125f/size);
            if(x*x+y*y<radius*radius) {
                sumX+=x;sumY+=y;n++;
            }
        }
        if(n) { a=sumX/n;b=sumY/n; }
        return n/64.f;
    }

    bool shade(int x,int y,int size,float* rgba,float* probe) const {
        // The plane shows a two-block square. On the sphere use its
        // orthographic projection as UVs, also for the grain direction.
        float a=(2*x+1.f)/size-1.f,b=1.f-(2*y+1.f)/size;
        const bool plane=c[10]>0;
        const float alpha=plane?1.f:coverage(a,b,size);
        if(!alpha) return false;
        const float r2=sat((a*a+b*b)/(.94f*.94f));
        const float u=(a+1.f)*.5f,v=(b+1.f)*.5f;
        const V eye=vec(0,0,1);
        Surface s{};
        s.ng=s.ns=plane?eye:unit(vec(a/.94f,b/.94f,sqrtf(1.f-r2)));
        s.point=vec(8,64,8)+(plane?vec(a,b,0):s.ng);
        s.metal=c[0]>=230?static_cast<unsigned char>(c[0]):0;
        s.pigment=s.metal?0:unsigned(c[0]);
        const V tint=vec(c[1],c[2],c[3]);
        s.albedo=s.metal?gray(0.f):graphics::bound(tint,0.f,ALBEDO_CAP);
        s.f0=s.metal?labMetal(s.metal)*tint:gray(.04f);
        s.alpha=c[4]*c[4];
        s.coat=static_cast<unsigned char>(255.f*c[5]+.5f);
        if(!s.metal) s.layer.share=-c[6];
        V grain=graphics::edit(s,u,v,vec(c[7],1,0));
        if(grain.x>0 && !s.metal && s.layer.share==0.f)
            s.layer=wood::map(grain,vec(1,0,0),vec(0,1,0),1,0,0,1);

        const Bsdf material=makeBsdf(s,eye,0);
        double r=0,g=0,blue=0;
        for(const Lamp& lamp:lamps) {
            const bool key=&lamp==lamps.data();
            if(!key && c[11]==0.f) continue;
            auto parts=evalBsdfParts(material,eye,lamp.direction);
            // Rain in the game skips metals. This studio can also place
            // water over a brushed conductor. Its directional metal branch
            // returns before the isotropic film is evaluated. Recover just
            // the outer term with the same normal, coverage and roughness.
            // No lobe proposal is used for these three fixed directions.
            if(material.coat && metalId(material) && graphics::active(params.shaders,graphics::Anisotropy)) {
                Bsdf outer=material;
                outer.response=0;
                parts.film=evalBsdfParts(outer,eye,lamp.direction).film;
            }
            for(int j=0;j<count;j+=NW) {
                const auto scatter=bsdfSpectrum(material,parts,packets[j/NW]);
                for(int i=0;i<NW && i+j<count;i++) {
                    const int k=i+j;
                    const double value=scatter.v[i];
                    const V weight=lamp.weights[k];
                    r+=value*weight.x;g+=value*weight.y;blue+=value*weight.z;
                    if(probe) {
                        if(key) {
                            probe[3*k]=lamp.power[k];
                            probe[3*k+1]=float(value);
                        }
                        probe[3*k+2]+=float(value*lamp.power[k]);
                    }
                }
            }
        }
        rgba[0]=float(r);rgba[1]=float(g);rgba[2]=float(blue);rgba[3]=alpha;
        return true;
    }

    void image(int size,float* target,unsigned ticket) const {
        std::atomic<int> next{0};
        auto work=[&] {
            for(int y;epoch.load()==ticket && (y=next.fetch_add(1))<size;)
                for(int x=0;x<size;x++) shade(x,y,size,target+4*(y*size+x),nullptr);
        };
        auto first=std::async(std::launch::async,work);
        auto second=std::async(std::launch::async,work);
        work();
        first.get();second.get();
        if(ticket!=epoch.load()) throw std::runtime_error("Preview superseded");
    }
};

std::vector<float> run(const Setup& c,graphics::Archive& pack,const float* sensor,int size,int bands,int x,int y) {
    // The CPU form of the device headers reads one parameter block.
    // Install one immutable block per call, shared only by the row workers.
    static std::mutex gate;
    std::lock_guard<std::mutex> guard(gate);
    const auto ticket=epoch.load();
    static const auto table=reflectance::fitTable();
    OfflineParams settings{};
    settings.rgbTable=table.data();
    settings.waterDispersion=1;
    struct Clear { ~Clear() { params=Params{}; } } clear;
    params.offline=&settings;
    params.camera[C_FEATURES]=float(ROUGH_DIFFUSE);
    params.camera[C_WET]=c[5];
    params.camera[C_DAYLIGHT]=1.f;
    const V light=axis(c[8],c[9]);
    params.camera[14]=light.x;params.camera[15]=light.y;params.camera[16]=light.z;
    params.shaders=pack.bind(pack.words.data(),params.camera);
    Studio rig(c,sensor,bands);
    std::vector<float> out;
    if(x<0) {
        out.resize(4*size*size);
        rig.image(size,out.data(),ticket);
    } else {
        out.resize(4+3*Samples);
        require(rig.shade(x,y,size,out.data(),out.data()+4));
    }
    for(float value:out)
        if(!std::isfinite(value)) throw std::runtime_error("Nonfinite spectral result");
    return out;
}

std::vector<float> read(JNIEnv* e,jfloatArray src,size_t limit) {
    require(src && size_t(e->GetArrayLength(src))<=limit);
    std::vector<float> v(e->GetArrayLength(src));
    if(!v.empty()) e->GetFloatArrayRegion(src,0,jsize(v.size()),v.data());
    if(e->ExceptionCheck()) throw std::runtime_error("Could not read input");
    for(float f:v) require(std::isfinite(f) && fabsf(f)<=1.e7f);
    return v;
}
} // namespace

extern "C" JNIEXPORT void JNICALL Java_dev_spectralgi_material_LabPreview_cancel(JNIEnv*,jclass) {
    epoch.fetch_add(1);
}

extern "C" JNIEXPORT jfloatArray JNICALL Java_dev_spectralgi_material_LabPreview_evaluate(
    JNIEnv* e,jclass,jfloatArray setup,jfloatArray code,jfloatArray observer,jint size,jint bands,jint x,jint y) {
    try {
        require(size>0 && size<=512 && bands>0 && bands<=Samples);
        require((x==-1 && y==-1) || (x>=0 && x<size && y>=0 && y<size && bands==Samples));
        const auto in=read(e,setup,Controls);
        const auto weights=read(e,observer,3*Samples);
        const auto words=read(e,code,4*graphics::MAX_WORDS);
        require(in.size()==Controls && weights.size()==3*Samples && words.size()%4==0);
        Setup c{};
        std::copy(in.begin(),in.end(),c.begin());
        validate(c);
        graphics::Archive pack;
        pack.words.resize(words.size()/4);
        static_assert(sizeof(F4)==4*sizeof(float));
        if(!words.empty()) std::memcpy(pack.words.data(),words.data(),words.size()*sizeof(float));
        pack.verify();
        auto result=run(c,pack,weights.data(),size,bands,x,y);
        auto values=e->NewFloatArray(jsize(result.size()));
        if(values) e->SetFloatArrayRegion(values,0,jsize(result.size()),result.data());
        return values;
    } catch(const std::exception& error) {
        if(!e->ExceptionCheck()) e->ThrowNew(e->FindClass("java/lang/IllegalArgumentException"),error.what());
        return nullptr;
    }
}
