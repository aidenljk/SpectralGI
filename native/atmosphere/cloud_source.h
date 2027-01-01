#pragma once
// Host only. The solar tables already include a uniform source. A variable
// Moon needs the point response instead. Integrate the same spherical cap
// as the light sampler before projecting the cloud radiance onto the sky.
#include "../phase_profiles.h"
#include "../cloud_source_data.h"
#include "../ice_source_data.h"
#include <memory>
#include <mutex>
#include <vector>

namespace cloudDrops {

// Only decode radii currently needed. All render contexts may share
// these immutable point responses regardless of phase or disc size.
inline const CloudProfile& source(int index,bool ice) {
    struct Entry {
        std::once_flag ready;
        std::unique_ptr<CloudProfile> value;
    };
    static Entry bank[profiles+2];
    auto& entry=bank[index+(ice?profiles:0)];
    std::call_once(entry.ready,[&] {
        auto value=std::make_unique<CloudProfile>();
        if(ice) {
            using namespace ice_source_data;
            decodeOne<2>(*value,index,scale,weights,basis,iceDegrees,true);
        } else {
            using namespace cloud_source_data;
            decodeOne<profiles>(*value,index,scale,weights,basis,degrees,false);
        }
        entry.value=std::move(value);
    });
    return *entry.value;
}

// Each entry maps a contiguous interval of point-source samples to a
// single scattering angle. The same weights serve all wavelengths.
class Aperture {
    static constexpr double pi=3.14159265358979323846;
    struct Ring { unsigned first,count,at; };
    std::array<Ring,angles> rings{};
    std::vector<float> weights;
    std::array<double,angles> area{};
    std::array<std::unique_ptr<CloudProfile>,profiles> cache;
    float cap;
    bool frozen;

    struct Sample { double s,c,f; };
    using Triplet=std::array<Sample,3>;

    static Triplet quadrature(double a,double b,double lo,double hi) {
        constexpr double p=.774596669241483377;
        Triplet out;
        for(int k=-1;k<=1;++k) {
            const double x=.5*(lo+hi)+k*p*(.5*(hi-lo));
            out[k+1]={std::sin(x),std::cos(x),(x-a)/(b-a)};
        }
        return out;
    }

    static double arc(double c) {
        if(c<=-1.) return pi;
        if(c>=1.) return 0.;
        // 2 asin(sqrt((1-c)/2)). The omitted term is below 2e-10
        // relative on this interval. Handle the poles separately.
        const double s=1.-c;
        if(s<.04) return std::sqrt(2.*s)*(1.+s*(1./12.+s*(3./160.+s*(5./896.+s*(35./18432.)))));
        return std::acos(c);
    }

    void makeKernel() {
        std::array<double,angles> t{};
        // Only two cells per ring can be cut by the cap. All other
        // cells can reuse the same three Gauss nodes and trig values.
        std::vector<Triplet> grid(angles-1);
        const double radius=std::acos(1.-cap);
        for (int i=0;i<angles;++i)
            t[i]=(frozen?iceDegrees(i):degrees(i))*(pi/180.);
        for (int i=1;i<angles;++i) {
            const double a=t[i-1], b=t[i];
            grid[i-1]=quadrature(a,b,a,b);
            const double mean=(std::sin(b)-std::sin(a))/(b-a);
            area[i-1]+=2.*pi*(std::cos(a)-mean);
            area[i]+=2.*pi*(mean-std::cos(b));
        }
        weights.reserve(size_t(angles)*(4+unsigned(2.*radius*angles/pi)));
        unsigned start=0;
        for (unsigned i=0;i<angles;++i) {
            const double from=std::max(0.,t[i]-radius), to=std::min(pi,t[i]+radius);
            const double a=std::sin(t[i]), b=std::cos(t[i]);
            while (start+1<angles-1 && t[start+1]<=from) ++start;
            const unsigned at=unsigned(weights.size());
            weights.push_back(0.f);
            double total=0.;
            for (unsigned j=start;j<angles-1 && t[j]<to;++j) {
                const double lo=std::max(from,t[j]), hi=std::min(to,t[j+1]);
                const double half=.5*(hi-lo);
                // Integrate each linear angular basis function within
                // the cap. The visible arc is 2 acos(c), including a
                // full circle near a pole. Common factors cancel below.
                Triplet edge;
                const Triplet* nodes=&grid[j];
                if(lo>t[j] || hi<t[j+1]) {
                    edge=quadrature(t[j],t[j+1],lo,hi);
                    nodes=&edge;
                }
                double lhs=0.,rhs=0.;
                for (int k=0;k<3;++k) {
                    const auto& node=(*nodes)[k];
                    const double c=(1.-cap-b*node.c)/std::max(1.e-25,a*node.s);
                    const double w=half*(k==1?8.:5.)*node.s*arc(c);
                    lhs+=w*(1.-node.f);
                    rhs+=w*node.f;
                }
                weights.back()+=float(lhs);
                weights.push_back(float(rhs));
                total+=lhs+rhs;
            }
            for (size_t j=at;j<weights.size();++j) weights[j]=float(weights[j]/total);
            rings[i]={start,unsigned(weights.size())-at,at};
        }
    }

    const CloudProfile& profile(int index) {
        if (cache[index]) return *cache[index];
        const auto& in=source(index,frozen);
        auto result=std::make_unique<CloudProfile>();
        const auto observer=phaseTable::observerWeights<wavelengths>(frozen);
        V integrated[angles]{};
        for (int l=0;l<wavelengths;++l) {
            double norm=0.;
            for (int i=0;i<angles;++i) {
                const auto r=rings[i];
                const float* row=in.phase[l]+r.first;
                const float* w=weights.data()+r.at;
                // Four independent partial sums let the compiler use
                // vector instructions without unsafe reassociation.
                float lane[4]{};
                unsigned k=0;
                for(;k+3<r.count;k+=4)
                    for(unsigned j=0;j<4;++j) lane[j]+=w[k+j]*row[k+j];
                float sum=(lane[0]+lane[1])+(lane[2]+lane[3]);
                for(;k<r.count;++k) sum+=w[k]*row[k];
                norm+=area[i]*sum;
                result->phase[l][i]=sum;
            }
            // Convolution preserves flux exactly in the continuum.
            // Compensate the small quadrature and grid interpolation error.
            const float scale=float(1./norm);
            for (int i=0;i<angles;++i) {
                result->phase[l][i]*=scale;
                integrated[i]=integrated[i]+observer[l]*result->phase[l][i];
            }
        }
        for (int i=0;i<angles;++i) result->neutral[i]=four(integrated[i],0.f);
        cache[index]=std::move(result);
        return *cache[index];
    }

public:
    Aperture(float oneMinusCos,bool ice):cap(oneMinusCos),frozen(ice) { makeKernel(); }
    bool matches(float size,bool ice) const { return cap==size && frozen==ice; }
    void evaluate(float phase,CloudProfile& out) {
        const int i=frozen || phase<=effective[1]?0:1;
        const float t=frozen?sat(ICE_PROFILE-phase):
                sat(float((phase-effective[i])/(effective[i+1]-effective[i])));
        if (t==0.f || t==1.f) out=profile(i+int(t));
        else blend(profile(i),profile(i+1),t,out);
    }
};
} // namespace cloudDrops
