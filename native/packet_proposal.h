#pragma once
#include "graphics_eval.cuh"
#include "transport/readout.cuh"
#include <array>
#include <stdexcept>
#include <vector>

// Host only. The normalized density is determined by integer ticket
// counts, not the desired continuous weights. Use that same density on
// every device. The serialized program never contains the derived table.
namespace graphics {

namespace sampling {
constexpr int count=512, stride=8192, total=count*stride;
using Mass=std::array<int,count>;
using Spectrum=std::array<double,470>;

inline Mass reference() {
    Mass mass{};
    for(int i=0;i<count;++i) {
        const unsigned code=packetAliases[i];
        mass[i]+=code&65535;
        mass[code>>16]+=stride-int(code&65535);
    }
    return mass;
}

// A pack describes importance, not the spectral integrand. Midpoints
// inside each 1 nm bin are used only to estimate this proposal. The
// transport paths still evaluate continuous wavelengths and their PDFs.
inline Spectrum importance(const View& v) {
    Spectrum weight{};
    Inputs in{};
    in.value=gray(1.f);
    for(int i=0;i<int(weight.size());++i) {
        for(int k=0;k<4;++k) {
            in.wavelength=LAMBDA_MIN+i+(k+.5f)*.25f;
            const float f=evaluate(v,Wavelength,in).x;
            weight[i]+=.25*double(fmaxf(0.f,f));
        }
    }
    return weight;
}

inline Mass quantize(const Mass& base,const Spectrum& w) {
    std::array<double,count> score{};
    double all=0.;
    for(int i=0;i<count;++i) if(base[i]) {
        for(float a:packetRules[i].interval) score[i]+=w[int(std::abs(a))-int(LAMBDA_MIN)];
        score[i]*=base[i];
        all+=score[i];
    }
    if(!(all>0.) || !std::isfinite(all)) return base;

    // Retain the original support. Every occupied rule also needs
    // enough subintervals for the continuous jitter, even in far red.
    // Project the requested masses onto these lower bounds. A constant
    // score stays at the original counts because the generator enforces
    // the same lower bound, including on re-fitting a different observer.
    constexpr int minimum=PacketMinTickets;
    double excess=0.;
    int budget=total;
    for(int i=0;i<count;++i) if(base[i]) {
        score[i]=std::max(0.,.1*base[i]+score[i]*(.9*total/all)-minimum);
        budget-=minimum;
        excess+=score[i];
    }
    // Round the cumulative distribution, never individual counts.
    Mass mass{};
    int prev=0;
    double cumulative=0.;
    for(int i=0;i<count;++i) {
        if(base[i]) cumulative+=minimum+score[i]*(budget/excess);
        const int top=int(cumulative+.5);
        mass[i]=top-prev;
        if((base[i]>0)!=(mass[i]>0) || mass[i]<0) throw std::logic_error("lost wavelength support");
        prev=top;
    }
    if(prev!=total) throw std::logic_error("invalid wavelength mass");
    return mass;
}

// Alias sampling with exact integer areas. Each slot has two possible
// destinations. Store where both subintervals begin in the destination
// rule, with the coin value itself added back in the device kernel.
inline void build(const Mass& base,const Mass& mass,F4* table) {
    Mass remaining=mass,small{},large{},used{};
    int ns=0,nl=0;
    auto push=[&](int i) {
        if(remaining[i]<stride) small[ns++]=i;
        else large[nl++]=i;
    };
    for(int i=0;i<count;++i) push(i);
    while(ns>0) {
        if(nl<=0) throw std::logic_error("wavelength alias underflow");
        const int lo=small[--ns],hi=large[--nl],cut=remaining[lo];
        table[lo]={float(cut),float(hi),float(used[lo]),float(used[hi]-cut)};
        used[lo]+=cut;
        used[hi]+=stride-cut;
        remaining[hi]-=stride-cut;
        push(hi);
    }
    while(nl>0) {
        const int i=large[--nl];
        table[i]={float(stride),float(i),float(used[i]),0.f};
        used[i]+=stride;
    }
    if(used!=mass) throw std::logic_error("wavelength alias mismatch");
    for(int i=0;i<count;++i)
        table[i+count]=mass[i]?F4{1.f/mass[i],float(mass[i])/base[i],0.f,0.f}:F4{};
}
// The Z and W components of the mass table are free. Store a second
// CDF there for stratified readout, without growing the archive or
// changing the four-lane proposal used by the path integrators.
inline void readoutCdf(const Spectrum& weight,F4* cdf) {
    static_assert(readout::Bins==std::tuple_size_v<Spectrum> && readout::Bins<=count);
    double sum=0.;
    for(double v:weight) sum+=v;
    const bool custom=sum>0. && std::isfinite(sum);
    double integral=0.;
    int start=0;
    for(int i=0;i<readout::Bins;++i) {
        // Retain half the uniform measure even for a one-bin proposal.
        integral+=.5/readout::Bins+.5*(custom?weight[i]/sum:1./readout::Bins);
        const int end=i+1==readout::Bins?readout::Tickets:int(integral*readout::Tickets+.5);
        if(end<=start) throw std::logic_error("lost wavelength interval");
        cdf[i].z=float(start);
        cdf[i].w=float(end-start);
        start=end;
    }
}
} // namespace sampling

inline std::vector<F4> weightedProgram(const View& v,const std::vector<F4>& words) {
    const auto base=sampling::reference();
    const auto weight=sampling::importance(v);
    const auto mass=sampling::quantize(base,weight);
    if(mass==base) return {};
    std::vector<F4> result=words;
    result.resize(words.size()+2*sampling::count);
    sampling::build(base,mass,result.data()+words.size());
    sampling::readoutCdf(weight,result.data()+words.size()+sampling::count);
    return result;
}

} // namespace graphics
