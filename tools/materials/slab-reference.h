#pragma once

// Independent volume walk used by the slab calibration tools.
#include "../../native/spectrum.cuh"
#include "../../native/slab_coefficients.cuh"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <stdexcept>
#include <vector>

namespace slab_reference {
using namespace diffusion;
struct Point { double radius,weight; };
struct Exits {
    std::vector<Point> samples;
    double flux{},radial{};
    void deposit(double radius,double weight) {
        if(radius>SUPPORT) return;
        samples.push_back({radius,weight});
        flux+=weight;
        radial+=radius*weight;
    }
    void sort() {
        if(!(flux>0.)) throw std::runtime_error("empty side, increase sample count");
        std::sort(samples.begin(),samples.end(),[](Point a,Point b){return a.radius<b.radius;});
    }
};

constexpr double index=1.31;
// Inside to air. Unpolarised exact dielectric, including total reflection.
inline double reflectance(double cosine) {
    const double u=1-index*index*(1-cosine*cosine);
    if(u<=0.) return 1.;
    const double out=std::sqrt(u);
    const double s=(index*cosine-out)/(index*cosine+out);
    const double p=(cosine-index*out)/(cosine+index*out);
    return .5*(s*s+p*p);
}

struct Walker {
    std::mt19937 rng;
    double x=0,y=0,z=0;
    double dx=0,dy=0,dz=1;
    double unit() {return (rng()+.5)/4294967296.;}
    void scatter(double g) {
        double c=2*unit()-1;
        if(g>0.) {
            const double t=(1-g*g)/(1+g*c);
            c=(1+g*g-t*t)/(2*g);
        }
        const double theta=6.283185307179586*unit();
        const double r=std::sqrt(std::max(0.,1-c*c));
        const double a=r*std::cos(theta),b=r*std::sin(theta);
        const double len=std::hypot(dx,dy);
        if(len<1.e-10) {dx=a;dy=b;dz=dz>0?c:-c;return;}
        const double u=dx/len,v=dy/len;
        dx=dx*c+a*dz*u-b*v;
        dy=dy*c+a*dz*v+b*u;
        dz=dz*c-a*len;
    }
    template<class Deposit>
    void incident(double d,double extinction,double albedo,double g,double sine,Deposit deposit) {
        // Snell refraction at entry with a horizontal projection along
        // +x. Condition on a collision, excluding the directly transmitted
        // beam. Weight absorption at collisions.
        dx=sine/index; dy=y=0; dz=std::sqrt(1-dx*dx);
        const double ballistic=std::exp(-d*extinction/dz);
        const double start=-std::log(ballistic+(1-ballistic)*unit())/extinction;
        x=start*dx; z=start*dz;
        double weight=1.;
        for(;;) {
            weight*=albedo;
            if(weight<.01) {
                if(unit()>=weight/.05) return;
                weight=.05;
            }
            scatter(g);
            double path=-std::log(unit())/extinction;
            while(true) {
                const double s=dz==0.?path:(dz>0?d-z:-z)/dz;
                if(s>=path) {x+=dx*path;y+=dy*path;z+=dz*path;break;}
                z=dz>0?d:0.;x+=dx*s;y+=dy*s;path-=s;
                if(unit()>reflectance(std::abs(dz))) {
                    deposit(std::hypot(x,y),weight);
                    return;
                }
                dz=-dz;
            }
        }
    }
    void walk(double d,double extinction,double albedo,double g,Exits (&side)[2]) {
        incident(d,extinction,albedo,g,0.,[&](double radius,double w) {
            side[dz>0].deposit(radius,w);
        });
    }
};

inline void simulate(Exits (&side)[2],SlabCoefficients c,double depth,int samples,double g,unsigned seed) {
    const double gamma=c.attenuation,S=c.scattering;
    // Match the two-flux attenuation at long range. K=2 mu_a and
    // gamma^2=3 mu_a (mu_a+mu_s'). This mapping does not determine g.
    const double K=gamma*gamma/(std::hypot(gamma,S)+S),ka=K*.5;
    const double ks=(2*(K+2*S)/3-ka)/(1-g);
    Walker photon{std::mt19937(seed)};
    for(int i=0;i<samples;i++) photon.walk(depth,ka+ks,ks/(ka+ks),g,side);
}
} // namespace slab_reference
