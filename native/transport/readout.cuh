#pragma once
#include "../spectrum.cuh"
// A whole shutter estimate can use many packets. Traverse the wavelength
// CDF in spectral order so adjacent strata do not land on unrelated
// members of the camera alias table. No hero or dispersion step follows.
namespace readout {
constexpr int Bins=int(LAMBDA_MAX-LAMBDA_MIN);
constexpr int Tickets=1<<24;
static_assert(Bins<=512);
SG void wavelength(float& lambda,float& pdf,float u,const F4* cdf) {
    // Shifted quadrature can round its last coordinate up to one.
    const float x=fminf(float(Tickets-1),u*float(Tickets));
    if(!cdf) {
        const float hi=__uint_as_float(__float_as_uint(LAMBDA_MAX)-1u);
        lambda=fminf(hi,LAMBDA_MIN+x*(float(Bins)/Tickets));
        pdf=1.f/Bins;
        return;
    }
    int bin=0;
    #pragma unroll
    for(int bit=256;bit;bit>>=1) {
        const int test=bin+bit;
        if(test<Bins && cdf[test].z<=x) bin=test;
    }
    const F4 a=cdf[bin];
    const float lo=LAMBDA_MIN+bin;
    const float hi=__uint_as_float(__float_as_uint(lo+1.f)-1u);
    lambda=fminf(hi,lo+(x-a.z)/a.w);
    pdf=a.w*(1.f/Tickets);
}
} // namespace readout
