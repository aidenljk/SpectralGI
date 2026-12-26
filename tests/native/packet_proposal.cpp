// Host proof by enumeration over all 24-bit input samples and alias
// ticket ranks. This test has no OptiX, Java or CUDA dependency.
#include "../../native/packet_proposal.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <random>

using namespace graphics::sampling;
static void require(bool ok,const char* what) {
    if(!ok) throw std::runtime_error(what);
}

struct Error {
    double sum=0,sum2=0;
    void add(double v) { sum+=v; sum2+=v*v; }
    double mean() const { return sum/(4*total); }
    double sigma() const { return std::sqrt(sum2/(4*total)-mean()*mean()); }
};

static void checkReadout(const Spectrum& weight) {
    std::array<F4,count> table{};
    readoutCdf(weight,table.data());
    int last=0;
    double flat=0.;
    for(int i=0;i<readout::Bins;i++) {
        const auto a=table[i];
        require(a.z==last && a.w>=readout::Tickets/(2*readout::Bins),"spectral readout support");
        last+=int(a.w);
        for(float x:{a.z,a.z+float(int(a.w)/2),float(last-1)}) {
            float lambda,pdf;
            readout::wavelength(lambda,pdf,x/readout::Tickets,table.data());
            require(lambda>=LAMBDA_MIN+i && lambda<LAMBDA_MIN+i+1,"readout boundary");
            require(pdf==a.w/readout::Tickets,"readout density");
            if(x==a.z) flat+=double(a.w)/(double(pdf)*readout::Tickets);
        }
    }
    require(last==readout::Tickets && flat==readout::Bins,"readout measure");
    for(float u:{0.f,.5f,1.f}) {
        float lambda,pdf;
        readout::wavelength(lambda,pdf,u,nullptr);
        require(lambda>=LAMBDA_MIN && lambda<LAMBDA_MAX && pdf==1.f/readout::Bins,"uniform readout");
    }
}

static void exhaust(const Spectrum& proposal) {
    checkReadout(proposal);
    const auto base=reference(),mass=quantize(base,proposal);
    std::array<F4,2*count> table{};
    build(base,mass,table.data());
    std::vector<unsigned char> seen(total);
    Mass start{};
    for(int i=1;i<count;++i) start[i]=start[i-1]+mass[i-1];
    for(int i=0;i<total;++i) {
        const int slot=i/stride,x=i%stride;
        const F4 t=table[slot];
        const bool low=x<int(t.x);
        const int id=low?slot:int(t.y),rank=x+int(low?t.z:t.w);
        require(id>=0 && id<count && rank>=0 && rank<mass[id],"outside ticket support");
        require(!seen[start[id]+rank]++,"ticket repeated");
    }

    std::array<double,470> zero{},first{},second{};
    Error direct,weighted;
    for(unsigned i=0;i<4u*total;++i) {
        const float u=float(i)*(1.f/float(4*total));
        const auto a=balancedPacket(u),b=weightedPacket(u,table.data());
        const int bin=int(b.l[0])-360;
        require(bin>=0 && bin<470 && b.pdf[0]>0,"invalid weighted wavelength");
        const double t=b.l[0]-(bin+360),w=1./(4.*total*b.pdf[0]);
        zero[bin]+=w;
        first[bin]+=t*w;
        second[bin]+=t*t*w;
        double x=0,y=0;
        for(int k=0;k<NW;++k) {
            x+=proposal[int(a.l[k])-360]/(NW*a.pdf[k]);
            y+=proposal[int(b.l[k])-360]/(NW*b.pdf[k]);
        }
        direct.add(x);
        weighted.add(y);
        if(i%251==0) {
            const float v=float((i+total)%(4*total))*(1.f/float(4*total));
            auto c=weightedPacket(v,table.data());
            for(int k=0;k<NW;++k)
                require(c.l[k]==b.l[(k+1)%NW] && c.pdf[k]==b.pdf[(k+1)%NW],"biased hero");
        }
    }
    double z=0,f=0,s=0;
    for(int i=0;i<470;++i) {
        z=std::max(z,std::abs(zero[i]-1.));
        f=std::max(f,std::abs(first[i]-.5));
        s=std::max(s,std::abs(second[i]-1./3));
    }
    std::printf("mass %.7g, first %.7g, second %.7g; estimate %.7f +/- %.7f -> %.7f +/- %.7f\n",
                z,f,s,direct.mean(),direct.sigma(),weighted.mean(),weighted.sigma());
    require(z<2.e-7 && f<.00002 && s<.0001,"bin integral");
    require(std::abs(direct.mean()-weighted.mean())<.000002,"proposal shifted integral");
    require(weighted.sigma()<.5*direct.sigma(),"expected narrower estimate");
}

int main() {
    Spectrum score{};
    const auto base=reference();
    checkReadout(score);
    require(quantize(base,score)==base,"zero proposal");
    for(int n:base) require(!n || n>=32,"inadequate reference support");
    for(double k:{1.,.001,3.5,1.e-16,1.e25}) {
        score.fill(k);
        require(quantize(base,score)==base,"constant proposal");
    }
    std::mt19937 rng(913);
    for(int trial=0;trial<3000;++trial) {
        std::array<F4,2*count> table{};
        for(auto& a:score) a=(rng()%8)?0.:std::ldexp(1.,int(rng()%120)-96);
        checkReadout(score);
        const Mass mass=quantize(base,score);
        for(int i=0;i<count;i++)
            require(base[i]?mass[i]>=32:mass[i]==0,"lost proposal support");
        build(base,mass,table.data());
    }
    for(int i=0;i<470;++i) score[i]=std::exp(-std::pow((i+360.5-538)/1.8,2));
    exhaust(score);
    score.fill(0.);
    score.back()=1.;
    exhaust(score);
    std::puts("PASS 3000 alias tables and all 2^24 inputs at two line spectra");
}
