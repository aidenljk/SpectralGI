#pragma once
// Unpolarised Lorenz-Mie scattering by a transparent sphere. Offline
// coefficient generator only. The renderer samples a convolved table.
// Conventions and numerical references in tools/spectrum/README.md.
#include <algorithm>
#include <cmath>
#include <complex>
#include <vector>

namespace mie {
constexpr double pi=3.14159265358979323846;

// Distilled water, 20 C. Daimon and Masumura (2007), 0.182 to 1.129 um.
inline double index(double nm) {
    const double t=nm*nm*1.e-6;
    return std::sqrt(1.+.5684027565*t/(t-.005101829712)+.1726177391*t/(t-.01821153936)
            +.02086189578*t/(t-.02620722293)+.1130748688*t/(t-10.69792721));
}

struct Sphere {
    double x,scatter=0.,extinction=0.;
    struct Term { double ar,ai,br,bi,f,g; };
    std::vector<Term> terms;

    Sphere(double size,double eta):x(size) {
        const double y=eta*x;
        const int last=int(x+4.3*std::cbrt(x)+8);
        const int tail=std::max(last,int(y+9.*std::cbrt(y)))+32;
        // Start well beyond the turning point of the interior wave.
        // Downward recurrence damps the arbitrary asymptotic seed.
        std::vector<double> derivative(last+1);
        double d=0.;
        for(int l=tail;l>1;--l) {
            const double k=l/y;
            d=k-1./(d+k);
            if(l<=last+1) derivative[l-1]=d;
        }
        using C=std::complex<double>;
        C prev(std::sin(x),std::cos(x)),cur=prev/x+C(-prev.imag(),prev.real());
        terms.reserve(last);
        for(int l=1;l<=last;l++) {
            auto wave=[&](double z) {
                const C value=cur*(z+l/x)-prev;
                return value.real()/value;
            };
            const C a=wave(derivative[l]/eta), b=wave(derivative[l]*eta);
            scatter+=(2*l+1)*(std::norm(a)+std::norm(b));
            extinction+=(2*l+1)*(a+b).real();
            const double weight=(2.*l+1)/(l*(l+1.));
            terms.push_back({weight*a.real(),weight*a.imag(),weight*b.real(),weight*b.imag(),
                             (2.*l+1)/l,(l+1.)/l});
            const C next=((2.*l+1)/x)*cur-prev;
            prev=cur;
            cur=next;
        }
        scatter*=2./(x*x);
        extinction*=2./(x*x);
    }

    // Differential scattering cross section / projected geometric area,
    // per steradian. The full spherical integral equals Q_sca, near 2 for
    // large spheres. The narrow forward diffraction lobe accounts for ~1.
    template<int N>
    void evaluate(const double* mu,double* result) const {
        double prev[N]{},cur[N],s0[N]{},s1[N]{},s2[N]{},s3[N]{};
        std::fill_n(cur,N,1.);
        int order=1;
        for(const auto& t:terms) {
            const double ell=order++;
            for(int j=0;j<N;++j) {
                const double f=mu[j]*cur[j],tau=ell*f-(ell+1)*prev[j];
                s0[j]+=t.ar*cur[j]+t.br*tau;
                s1[j]+=t.ai*cur[j]+t.bi*tau;
                s2[j]+=t.br*cur[j]+t.ar*tau;
                s3[j]+=t.bi*cur[j]+t.ai*tau;
                const double next=t.f*f-t.g*prev[j];
                prev[j]=cur[j];
                cur[j]=next;
            }
        }
        const double scale=.5/(pi*x*x);
        for(int j=0;j<N;++j)
            result[j]=scale*(s0[j]*s0[j]+s1[j]*s1[j]+s2[j]*s2[j]+s3[j]*s3[j]);
    }
    double phase(double mu) const {
        double p;
        evaluate<1>(&mu,&p);
        return p;
    }
};
} // namespace mie
