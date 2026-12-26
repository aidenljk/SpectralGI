#pragma once
// Spectral response of a localized velocity impulse in a pool with a
// reflecting boundary. Compute f_t(sqrt(L)) without a rectangular FFT:
// L is the symmetric grid Laplacian on the connected wet cells only.
#include <array>
#include <cmath>

namespace weather::ripples {
// L is positive semidefinite and bounded by 8 r^2. Project any of
// the temporal kernels onto a common X = I - L/(4 r^2) polynomial.
template<int r,int degree,int samples> struct Modes {
    using Series=std::array<float,degree+1>;
    double mode[degree+1][samples];
    double k[samples];
    Modes() {
        for(int j=0;j<samples;j++) {
            const double theta=3.14159265358979323846*(j+.5)/samples;
            for(int p=0;p<=degree;p++) mode[p][j]=(p?2.:1.)/samples*std::cos(p*theta);
            k[j]=std::sqrt(4*r*r*(1-std::cos(theta)));
        }
    }
    int project(Series& c,const double* amplitude,double tolerance=1.e-6) const {
        int last=0;
        for(int p=0;p<=degree;p++) {
            double sum=0;
            for(int j=0;j<samples;j++) sum+=mode[p][j]*amplitude[j];
            c[p]=float(sum);
            if(std::abs(sum)>tolerance) last=p;
        }
        // Enforce f(0)=0 despite truncation. A normalized Fejer kernel
        // concentrates the correction at the very lowest frequencies.
        double dc=0;
        for(int p=0;p<=last;p++) dc+=c[p];
        const double count=last+1;
        c[0]-=float(dc/count);
        for(int p=1;p<=last;p++) c[p]-=float(2*dc*(count-p)/(count*count));
        return last;
    }
};

struct Dispersion {
    static constexpr int degree=120, samples=192;
    struct Projection:Modes<RIPPLE_RATE,degree,samples> {
        double gain[samples],decay[samples];
        Projection() {
            for(int j=0;j<samples;j++) {
                // Laplacian of a Gaussian. Zero net volume, including at
                // the wall. Width and loss are artistic parameters in SI.
                const double k2=k[j]*k[j];
                gain[j]=-.048*k2*std::exp(-.5*.135*.135*k2);
                decay[j]=.42+.001*k2;
            }
        }
    };
    using Series=Projection::Series;

    // Linear gravity-capillary relation, with surface tension / density
    // for water. At nonuniform depth, use the reference depth here and
    // match phase speeds at one frequency in the spatial operator.
    static double omega2(double k,double depth) {
        return (9.80665+.0000725*k*k)*k*std::tanh(k*depth);
    }
    static float conductivity(double depth,double reference) {
        if(depth<=0) return 0.f;
        if(depth==reference) return 1.f;
        constexpr double wave=5.5;
        const double target=omega2(wave,depth);
        double lo=0.,hi=wave;
        for(int i=0;i<22;i++) {
            double mid=.5*(lo+hi);
            if(omega2(mid,reference)<target) lo=mid;
            else hi=mid;
        }
        return float((lo+hi)*(lo+hi)/(4*wave*wave));
    }
    static int coefficients(Series& c,double time,double depth) {
        static const Projection basis;
        double amplitude[samples];
        for(int j=0;j<samples;j++) {
            const double omega=std::sqrt(omega2(basis.k[j],depth));
            amplitude[j]=basis.gain[j]*std::exp(-time*basis.decay[j])*std::sin(omega*time)/omega;
        }
        return basis.project(c,amplitude);
    }
};
} // namespace weather::ripples
