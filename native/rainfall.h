#pragma once
#include <algorithm>
#include <cmath>

// Marshall-Palmer DSD (D in mm, R in mm/h). A visible streak represents a
// stratum of the distribution, not a drop with a centimetre-scale diameter.
// Keep the integral of the projected cross section, independent of thinning.
namespace sgi::rainfall {
constexpr double edges[]={1.8,2.15,2.6,3.3,6.0};
constexpr double representatives[]={1.96,2.35,2.90,3.78};
constexpr double pi=3.141592653589793;
struct Band { float probability,radius,speed; };

inline double rate(float strength,float storm,float density) {
    // The game supplies a wet/dry gradient, not a rain gauge. Light through
    // heavy rain at the nominal setting, with an extra convective component.
    return std::clamp(double(strength),0.,1.)*(10.+15.*std::clamp(double(storm),0.,1.))
            * std::clamp(double(density),0.,3.);
}
struct Distribution {
    explicit Distribution(double rate) : slope(4.1*std::pow(std::max(.001,rate),-.21)), wet(rate>0.) {}
    double countAbove(double d) const {
        return wet ? 8000./slope*std::exp(-slope*d) : 0.;
    }
    double areaAbove(double d) const {
        const double x=1./slope;
        return pi*.25e-6*countAbove(d)*(d*d+2.*x*(d+x));
    }
    // Optical area per metre left after the four explicit streak strata.
    double unresolved() const {
        return areaAbove(0.)-areaAbove(edges[0])+areaAbove(edges[4]);
    }
    // Relative impulse variance per square metre per second. Integrate
    // the incident flux times squared momentum, normalized by one
    // terminal-speed 2.8 mm drop. The wave response is linear in impulse.
    double impactPower() const {
        if(!wet) return 0.;
        const double ref=2.8*2.8*2.8*(9.65-10.3*std::exp(-.6*2.8));
        constexpr double step=6./128;
        double sum=0.;
        for(int i=0;i<128;i++) {
            const double d=(i+.5)*step;
            const double v=std::max(0.,9.65-10.3*std::exp(-.6*d));
            const double p=d*d*d*v/ref;
            sum+=8000.*std::exp(-slope*d)*v*p*p;
        }
        return sum*step;
    }
    Band band(int layer) const {
        const double a=edges[layer], b=edges[layer+1];
        const double count=countAbove(a)-countAbove(b);
        const double area=areaAbove(a)-areaAbove(b);
        // One representative per m^3. Rare large drops keep their low number
        // density. Fixed per-band speeds avoid re-seeding the lattice when R
        // changes. Atlas et al. terminal velocity, metres per second.
        const double p=std::clamp(count,0.,1.);
        const double r=p>0.?std::sqrt(area/(pi*p)):0.;
        const double v=9.65-10.3*std::exp(-.6*representatives[layer]);
        return {float(p),float(r),float(v)};
    }
    double slope;
    bool wet;
};
}
