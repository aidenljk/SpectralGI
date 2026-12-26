#include "../../native/packet_proposal.h"
#include "../../native/atmosphere/measurements.h"
#include "../../native/transport/photon_packets.h"
#include <array>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>

namespace {
constexpr unsigned count=1u<<24;

void permutation(const offline::PhotonPackets& order) {
    std::vector<bool> seen(count);
    for(unsigned i=0;i<count;++i) {
        const unsigned k=order.ticket(i);
        assert(k<count && !seen[k]);
        seen[k]=true;
    }
}

struct Moment {
    double x=0.,y=0.,z=0.,squared=0.;
    void add(V v) {
        x+=v.x; y+=v.y; z+=v.z;
        squared+=double(v.x)*v.x+double(v.y)*v.y+double(v.z)*v.z;
    }
    double variance(double n) const { return squared/n-(x*x+y*y+z*z)/(n*n); }
    double error(double n) const { return (squared/n-2.*(x+y+z)/n+3.)/3.; }
};

struct Film {
    V flat{},hero{},solar{};
    std::array<V,13> line{},broad{};
    void sample(float u) {
        auto w=balancedPacket(u);
        flat=flat+spectrumToRgb(sp(1.f),w);
        for(int i=0;i<4;++i) {
            const V value=xyzToRgbE(cieXYZ(w.l[i]))*(1.f/(4*CIE_Y_INTEGRAL*w.pdf[i]));
            const float index=std::clamp((w.l[i]-360.f)*40.f,0.f,18800.f);
            const int k=std::min(int(index),18799);
            const auto* sun=atmosphere::measurements::sun+k;
            const float irradiance=(float(sun[0])+(float(sun[1])-float(sun[0]))*(index-k))/20000.f;
            solar=solar+value*irradiance;
            for(unsigned j=0;j<line.size();++j) {
                float d=w.l[i]-(420.f+20.f*j);
                line[j]=line[j]+value*expf(-.5f*d*d);
                broad[j]=broad[j]+value*expf(-.005f*d*d);
            }
        }
        terminateSecondary(w);
        hero=hero+spectrumToRgb(sp(1.f),w);
    }
};

struct Statistics {
    Moment flat,hero,solar;
    std::array<Moment,13> line,broad;
    void add(const Film& film,float scale) {
        flat.add(film.flat*scale);
        hero.add(film.hero*scale);
        solar.add(film.solar*scale);
        for(unsigned i=0;i<line.size();++i) {
            line[i].add(film.line[i]*scale);
            broad[i].add(film.broad[i]*scale);
        }
    }
    static double variance(const std::array<Moment,13>& spectra,double n) {
        double sum=0.;
        for(const auto& m:spectra) sum+=m.variance(n);
        return sum;
    }
};

void quality(const offline::PhotonPackets& order) {
    constexpr int trials=512;
    Statistics before[3]{},after[3]{};
    for(unsigned seed=1;seed<=trials;++seed) {
        Film old{},fresh{};
        unsigned j=0;
        for(unsigned i=0;i<512;++i) {
            const unsigned g=hash32(seed^0x51ed270bu)+i*0x9e3779b9u;
            old.sample(float(g>>8)*(1.f/count));
            fresh.sample(order.sample(seed,i,false));
            if(i==95 || i==127 || i==511) {
                before[j].add(old,1.f/(i+1));
                after[j++].add(fresh,1.f/(i+1));
            }
        }
    }
    for(int i=0;i<3;++i) {
        const auto& a=before[i];
        const auto& b=after[i];
        const double old=std::sqrt(a.hero.error(trials)),now=std::sqrt(b.hero.error(trials));
        const double narrow=Statistics::variance(b.line,trials)/Statistics::variance(a.line,trials);
        const double broad=Statistics::variance(b.broad,trials)/Statistics::variance(a.broad,trials);
        std::printf("%d spp hero RMSE %.6g -> %.6g, line and broad variance ratios %.5g %.5g\n",
                    i==0?96:i==1?128:512,old,now,narrow,broad);
        assert(now<.25*old && b.flat.error(trials)<1.2*a.flat.error(trials));
        assert(narrow<1.08 && broad<.85);
    }
}

// With no dispersion a packet stays together. Match the actual irradiance
// samples and independent sets of broad and narrow test emitters.
void fullQuality(const offline::PhotonPackets& dispersed,const offline::PhotonPackets& intact) {
    constexpr int trials=1024;
    constexpr unsigned stops[]={8,96,128,512};
    Statistics a[4]{},b[4]{};
    for(unsigned seed=1;seed<=trials;++seed) {
        Film first{},second{};
        unsigned j=0;
        for(unsigned i=0;i<512;++i) {
            first.sample(dispersed.sample(seed,i,false));
            second.sample(intact.sample(seed,i,false));
            if(i+1==stops[j]) {
                a[j].add(first,1.f/stops[j]);
                b[j].add(second,1.f/stops[j]);
                ++j;
            }
        }
    }
    for(int j=0;j<4;++j) {
        const double solar=b[j].solar.variance(trials)/a[j].solar.variance(trials);
        const double line=Statistics::variance(b[j].line,trials)/Statistics::variance(a[j].line,trials);
        const double broad=Statistics::variance(b[j].broad,trials)/Statistics::variance(a[j].broad,trials);
        const double flat=b[j].flat.error(trials)/a[j].flat.error(trials);
        std::printf("intact %u spp variance ratio solar %.5g line %.5g broad %.5g white MSE ratio %.5g\n",
                    stops[j],solar,line,broad,flat);
        assert(solar<.65 && line<.9 && broad<.85 && flat<1.25);
    }
}

void addresses(offline::PhotonPackets& order) {
    for(unsigned pass:{0u,1u,33u,65536u,count-1,count,count+1,0x7fffffffu}) {
        const unsigned rank=unsigned(order.sample(42,pass,true)*count);
        assert(rank<count && order.ticket(rank)==unsigned(order.sample(42,pass,false)*count));
    }
    assert(order.sample(42,0,false)!=order.sample(42,count,false));
    for(unsigned k=0;k<=12;++k) {
        std::vector<bool> used(1u<<k);
        for(unsigned pass=0;pass<used.size();++pass) {
            const auto cell=unsigned(order.sample(31,pass,true)*used.size());
            assert(cell<used.size() && !used[cell]);
            used[cell]=true;
        }
    }
}
} // namespace

int main() {
    offline::PhotonPackets order;
    permutation(order);
    addresses(order);
    quality(order);
    offline::PhotonPackets intact(nullptr,false);
    permutation(intact);
    addresses(intact);
    fullQuality(order,intact);
    const float basic=order.sample(31,110,false);
    using namespace graphics::sampling;
    const auto base=reference();
    Spectrum weights{};
    weights[532-360]=1.;
    std::array<F4,2*graphics::sampling::count> table{};
    build(base,quantize(base,weights),table.data());
    const offline::PhotonPackets custom(table.data());
    permutation(custom);
    const offline::PhotonPackets weightedIntact(table.data(),false);
    for(unsigned i=0;i<1024;++i)
        assert(weightedIntact.sample(57,i,false)==custom.sample(57,i,false));
    assert(custom.sample(31,110,true)==custom.sample(31,110,false));
    assert(custom.sample(31,110,false)!=basic);
    assert(order.sample(31,110,false)==basic);
    std::puts("PASS shared photon packet order, custom proposal and full 24-bit domains");
}
