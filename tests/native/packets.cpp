#include "../../native/spectrum.cuh"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <stdexcept>

namespace {
void require(bool ok,const char* message) {
    if(!ok) throw std::runtime_error(message);
}
struct Stats {
    double sum[3]{},squared{};
    void add(V x) {
        sum[0]+=x.x;sum[1]+=x.y;sum[2]+=x.z;
        squared+=dot3(x,x);
    }
    double rms(int n) const {
        double v=squared/n;
        for(auto s:sum) v-=(s/n)*(s/n);
        return std::sqrt(std::max(v/3.,0.));
    }
};
struct Response {
    Stats white,hero,red,line;
    void add(Wavelengths w) {
        SP slope,lineLight;
        for(unsigned i=0;i<NW;++i) {
            const float l=w.l[i];
            slope.v[i]=1.f/(1.f+expf((575.f-l)/15.f));
            lineLight.v[i]=expf(-.5f*(l-532.f)*(l-532.f));
        }
        white.add(spectrumToRgb(sp(1.f),w));
        red.add(spectrumToRgb(slope,w));
        line.add(spectrumToRgb(lineLight,w));
        terminateSecondary(w);
        hero.add(spectrumToRgb(sp(1.f),w));
    }
};
}

int main() {
    static_assert(NW==4);
    constexpr unsigned N=1u<<24;
    double mass[470]{},first[470]{},second[470]{};
    for(unsigned k=0;k<N;++k) {
        const Wavelengths w=balancedPacket(float(k)*(1.f/N));
        const float l=w.l[0];
        require(l>=360.f && l<830.f && w.pdf[0]>0.f,"interval or hero density");
        const int i=int(l)-360;
        const double t=l-(360+i),weight=1./(double(N)*w.pdf[0]);
        mass[i]+=weight;
        first[i]+=weight*t;
        second[i]+=weight*t*t;
        if(k%257u==0) {
            auto rotated=balancedPacket(float((k+(1u<<22))&(N-1))*(1.f/N));
            for(int j=0;j<NW;++j)
                require(w.l[(j+1)%NW]==rotated.l[j] && w.pdf[(j+1)%NW]==rotated.pdf[j],"hero rotation");
        }
    }
    double a=0,b=0,c=0;
    for(int i=0;i<470;++i) {
        a=std::max(a,std::abs(mass[i]-1.));
        b=std::max(b,std::abs(first[i]-.5));
        c=std::max(c,std::abs(second[i]-1./3.));
    }
    std::printf("All 2^24 inputs, max per-interval errors: integral %.9g first %.9g second %.9g\n",a,b,c);
    require(a<1.e-6 && b<2.e-5 && c<.001,"spectral measure");
    constexpr int count=1<<20;
    Response old{},fresh{};
    unsigned seed=1;
    for(int i=0;i<count;i++) {
        const float u=random01(seed);
        old.add(sampleWavelengths(u));
        fresh.add(balancedPacket(u));
    }
    auto compare=[&](const char* name,Stats x,Stats y,double threshold) {
        printf("%s RMS %.8f -> %.8f means %.6f %.6f %.6f\n",name,x.rms(count),y.rms(count),
               y.sum[0]/count,y.sum[1]/count,y.sum[2]/count);
        require(y.rms(count)<threshold*x.rms(count),"variance regression");
        for(int j=0;j<3;j++)
            require(std::abs(x.sum[j]-y.sum[j])/count<.0001+8*(x.rms(count)+y.rms(count))/sqrt(double(count)),"mean regression");
    };
    compare("white",old.white,fresh.white,.05);
    compare("hero",old.hero,fresh.hero,.94);
    compare("red",old.red,fresh.red,.6);
    compare("532nm",old.line,fresh.line,1.12);
    puts("PASS continuous wavelengths, hero rotation, dispersive collapse and camera estimates");
}
