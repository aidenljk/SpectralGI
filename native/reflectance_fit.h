#pragma once
// Host-only sigmoid fit under illuminant E. We need half a cylinder:
// reflecting the target through neutral grey negates all coefficients.
// Generate the complementary half and copy the seam exactly.
#include "spectrum.cuh"
#include <array>
#include <cmath>
#include <vector>
#include <algorithm>
#include <stdexcept>

namespace reflectance {
namespace fit {
using Coefficients = std::array<double,3>;
constexpr int Samples=470;
struct Node { double t; Coefficients rgb; };
struct Curve {
    double error{};
    Coefficients residual{};
    double jacobian[3][3]{};
};

struct Sensor {
    Node nodes[Samples];
    Sensor() {
        for(int i=0;i<Samples;++i) {
            const float nm=360.5f+i;
            const V w=xyzToRgbE(cieXYZ(nm))*(1.f/CIE_Y_INTEGRAL);
            nodes[i]={(nm-550.)/125.,{w.x,w.y,w.z}};
        }
    }
    // Exact Jacobian of the discretized sensor. Use double precision
    // during fitting, especially at the six saturated corners.
    Curve evaluate(const Coefficients& p,const Coefficients& target) const {
        Curve f{};
        for(const auto& node:nodes) {
            const double t=node.t;
            const double u=(p[0]*t+p[1])*t+p[2];
            const double r=1./std::sqrt(1.+u*u), v=.5+.5*u*r, dv=.5*r*r*r;
            for(int j=0;j<3;++j) {
                const double d=dv*node.rgb[j];
                f.residual[j]+=v*node.rgb[j];
                f.jacobian[j][0]+=d*t*t;
                f.jacobian[j][1]+=d*t;
                f.jacobian[j][2]+=d;
            }
        }
        for(int j=0;j<3;++j) {
            f.residual[j]-=target[j];
            f.error+=f.residual[j]*f.residual[j];
        }
        return f;
    }

    static double det(const Curve& f) {
        const auto& m=f.jacobian;
        return m[0][0]*(m[1][1]*m[2][2]-m[1][2]*m[2][1])
             + m[0][1]*(m[1][2]*m[2][0]-m[1][0]*m[2][2])
             + m[0][2]*(m[1][0]*m[2][1]-m[1][1]*m[2][0]);
    }

    void solve(Coefficients& p,const Coefficients& target) const {
        auto f=evaluate(p,target);
        for(int it=0;it<24 && f.error>1e-16;++it) {
            const double denominator=det(f);
            if(std::abs(denominator)<1e-19) break;
            Coefficients step{};
            for(int j=0;j<3;++j) {
                auto next=f;
                for(int k=0;k<3;++k) next.jacobian[k][j]=f.residual[k];
                step[j]=det(next)/denominator;
            }
            for(double h=1.;h>=1./1024.;h*=.5) {
                Coefficients q{p[0]-h*step[0],p[1]-h*step[1],p[2]-h*step[2]};
                auto next=evaluate(q,target);
                if(next.error<f.error) { f=next; p=q; break; }
            }
        }
        if(!(f.error<1e-11)) throw std::runtime_error("Cannot fit the spectral reflectance table");
    }
};
} // namespace fit

inline std::vector<float> fitTable() {
    // Jakob & Hanika's sigmoid polynomial fitted along constant-hue
    // lines. Continue outwards from the common grey point.
    const fit::Sensor sensor;
    std::vector<float> result(Floats);
    for(int i=0;i<Steps*3;++i) {
        const int sector=i/Steps;
        constexpr double end=Corner;
        const double u=double(i%Steps)/Steps;
        const double x=std::min(u,1.-u)*(1.+2.*end);
        const double b=x<2.*end?x*x/(4.*end):x-end;
        const double h=u<=.5?b:1.-b;
        const fit::Coefficients pure=sector==0?fit::Coefficients{1.,h,0.}
                                   :sector==1?fit::Coefficients{1.-h,1.,0.}
                                             :fit::Coefficients{0.,1.,h};
        fit::Coefficients c{};
        for(int j=Rows-1;j>=0;--j) {
            const double a=double(j)/Rows,lo=.5*a*a;
            fit::Coefficients target{};
            for(int k=0;k<3;++k) target[k]=lo+(1.-2.*lo)*pure[k];
            sensor.solve(c,target);
            float* p=result.data()+3*(j*Pitch+i);
            for(int k=0;k<3;++k) {
                p[k]=float(c[k]);
                p[9*Steps+k]=-p[k];
                if(!i) p[18*Steps+k]=p[k];
            }
        }
    }
    return result;
}
} // namespace reflectance
