// Colourimetric regression independent of the host fitter's midpoint rule.
// Three-point Gauss-Legendre on every interval exactly integrates each cubic
// absorber times the linear observer. The sigmoid is integrated numerically.
#include "../../native/reflectance_fit.h"
#include "../../native/absorption.cuh"
#include "../../native/pigment.cuh"
#include <cstdio>
#include <cstdlib>
#include <random>

namespace {
void check(bool ok,const char* message) {
    if(!ok) throw std::runtime_error(message);
}
constexpr int N=470*3, L=(N+NW-1)/NW;
struct Integral {
    double r{},g{},b{};
    void add(V m,double x) { r+=x*m.x; g+=x*m.y; b+=x*m.z; }
    double error(V target) const {
        return std::max({std::abs(r-target.x),std::abs(g-target.y),std::abs(b-target.z)});
    }
    static double encode(double x) {
        return 255.*(x<=.0031308?12.92*x:1.055*std::pow(x,1./2.4)-.055);
    }
    double srgb(V target) const {
        return std::max({std::abs(encode(r)-encode(target.x)),std::abs(encode(g)-encode(target.y)),
                         std::abs(encode(b)-encode(target.z))});
    }
};
struct Sensor {
    Wavelengths packet[L]{};
    V response[L*NW]{};
    Sensor() {
        for(int i=0;i<N;i++) {
            const float nm=float(360.5+i/3+(i%3-1)*std::sqrt(.15));
            packet[i/NW].l[i%NW]=nm;
            response[i]=xyzToRgbE(cieXYZ(nm))*((i%3==1?8.f:5.f)/(18.f*CIE_Y_INTEGRAL));
        }
    }
    template<typename F> Integral integrate(F eval) const {
        Integral a;
        for(int i=0;i<L;i++) {
            const SP v=eval(packet[i]);
            for(int k=0;k<NW;k++) {
                check(v.v[k]>=0 && v.v[k]<=1.0000002f,"non-passive or non-finite");
                a.add(response[i*NW+k],v.v[k]);
            }
        }
        return a;
    }
};

void absorbers(const Sensor& sensor) {
    double worst=0,partition=0;
    V basis[]={vec(1,0,0),vec(0,1,0),vec(0,0,1)};
    for(V color:basis) {
        auto a=sensor.integrate([&](const Wavelengths& w){return absorption::spectrum(color,w);});
        worst=std::max(worst,a.error(color));
    }
    for(int i=0;i<=47000;i++) {
        const float nm=360+i*.01f;
        double total=0;
        for(V color:basis) {
            float u=absorption::coefficient(color,nm);
            check(u>=0 && u<=1.0000002f,"negative or amplifying absorption basis");
            total+=u;
        }
        partition=std::max(partition,std::abs(total-1.));
        check(absorption::coefficient(gray(.013f),nm)==.013f,"neutral glass");
    }
    std::printf("absorption inverse %.8g, partition %.8g\n",worst,partition);
    check(worst<1.e-6 && partition<2.e-7,"absorption colour or normalization");
}

void references(const Sensor& sensor,const float* table) {
    double referenceError=0,matchError=0;
    int outside=0;
    for(unsigned j=0;j<pigment::Count;j++) {
        auto sample=sensor.integrate([&](const Wavelengths& w) {
            SP x;
            for(int k=0;k<NW;k++) x.v[k]=pigment::at(j,w.l[k]);
            return x;
        });
        auto m=pigment::references[j].rgb;
        referenceError=std::max(referenceError,sample.error(m));
        if(maximum(-m)>0 || maximum(m)>1) { ++outside; continue; }
        for(int nm=360;nm<=830;nm++) {
            Wavelengths w{};
            for(int k=0;k<NW;k++) w.l[k]=nm;
            SP x=pigment::spectrum(table,m,w,j+1);
            matchError=std::max(matchError,std::abs(x.v[0]-pigment::sampleCodes[j][nm-360]/65535.));
        }
    }
    std::printf("USGS %u spectra, %d outside gamut, integral %.8g, node match %.8g\n",
                pigment::Count,outside,referenceError,matchError);
    check(outside==2 && referenceError<1.e-6 && matchError<1.e-7,"pigment data");
}

void spectra(const Sensor& sensor,const float* table,bool measured) {
    double linear=0,code=0;
    std::vector<double> errors;
    std::mt19937 rng(4567);
    auto test=[&](V rgb) {
        unsigned id=measured?1+errors.size()%pigment::Count:0;
        const auto a=sensor.integrate([&](const Wavelengths& w){return pigment::spectrum(table,rgb,w,id);});
        linear=std::max(linear,a.error(rgb));
        code=std::max(code,a.srgb(rgb));
        errors.push_back(a.srgb(rgb));
    };
    auto uniform=[&] {return (rng()>>8)*(1.f/16777216.f);};
    auto decode=[](float u){return u<=.04045f?u/12.92f:std::pow((u+.055f)/1.055f,2.4f);};
    for(int r=0;r<=16;r++) for(int g=0;g<=16;g++) for(int b=0;b<=16;b++)
        test(vec(r/16.f,g/16.f,b/16.f));
    for(int i=0;i<6000;++i) {
        const float r=uniform(),g=uniform(),b=uniform();
        test(vec(r,g,b));
        test(vec(decode(r),decode(g),decode(b)));
        test(vec(r,g,b)*.02f);
        test(vec(r,0,b));
        test(vec(1,g,b));
    }
    std::sort(errors.begin(),errors.end());
    const double p95=errors[errors.size()*95/100];
    std::printf("%s %zu spectra, peak linear %.8g, sRGB codes p95 %.6f max %.6f\n",
                measured?"matched":"sigmoid",errors.size(),linear,p95,code);
    check(linear<.0003 && code<.35 && p95<.08,"RGB reconstruction");
}
}
int main() {
    try {
        Sensor sensor;
        auto table=reflectance::fitTable();
        check(table.size()==reflectance::Floats,"RGB table size");
        absorbers(sensor);
        references(sensor,table.data());
        spectra(sensor,table.data(),false);
        spectra(sensor,table.data(),true);
        std::puts("PASS integrated reflectance and absorption");
    } catch(const std::exception& e) {
        std::printf("FAIL %s\n",e.what());
        return 1;
    }
}
