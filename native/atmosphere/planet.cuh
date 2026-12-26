#pragma once
// The optical-depth table is integrated in kilometres on a spherical planet.
// It stores *columns*, not colours. Turbidity, ground height and illumination can change without rebuilding it.
// Earth coefficients: Hillaire, "A Scalable and Production Ready Sky and Atmosphere Rendering Technique",
// Computer Graphics Forum 39 (2020), Table 1. The game uses its own world scale and accelerated clock.
namespace atmosphere {
constexpr float PLANET=6360.f, TOP=100.f;
SG float sq(float x) { return x*x; }
SG float mix1(float a,float b,float m) { return a+(b-a)*m; }
SG V transmittance(V tau) { return vec(expf(-tau.x),expf(-tau.y),expf(-tau.z)); }
SG float altitude(float h,float mu,float s) {
    // Rationalised for short horizontal segments near the observer.
    const float r=PLANET+h, delta=s*(2.f*r*mu+s);
    return h+delta/(r+sqrtf(fmaxf(0.f,r*r+delta)));
}
SG float pathLength(float h,float mu) {
    const float b=(PLANET+h)*mu;
    const float q=(TOP-h)*(2.f*PLANET+TOP+h);
    const float a=sqrtf(q+b*b);
    return b<0.f ? a-b : q/fmaxf(.001f,a+b);
}
SG V atmosphereDensity(float h) {
    return vec(expf(-h*.125f),expf(-h*(1.f/1.2f)),sat(1.f-fabsf(h-25.f)*(1.f/15.f)));
}
SG float horizonCos(float h) { return -sqrtf(h*(2.f*PLANET+h))/(PLANET+h); }
SG V molecular() { return vec(.005802f,.013558f,.0331f); }
SG V ozone() { return vec(.000650f,.001881f,.000085f); }
SG float phase(float g,float m) {
    const float q=1.f+g*g-2.f*g*m;
    return (.25f/PI)*(1.f-g*g)*rsqrtf(q)/q;
}

// Path integrals of air, aerosol and ozone number densities per unit column.
SG V columnsAt(int x,int y) {
    const float h=TOP*sq(y*(1.f/(AIR_H-1)));
    const float mu=mix1(horizonCos(h),1.f,sq(x*(1.f/(AIR_X-1))));
    const float end=pathLength(h,mu);
    V sum=gray(0.f);
    float s=0.f;
    constexpr int N=96;
    for (int i=1;i<=N;++i) {
        const float t=end*sq(i*(1.f/N));
        sum=sum+atmosphereDensity(fmaxf(0.f,altitude(h,mu,.5f*(s+t))))*(t-s);
        s=t;
    }
    return sum;
}
SG V solarColumns(const F4* table,float h,float mu) {
    h=clampf(h,0.f,TOP);
    const float b=horizonCos(h);
    const float v=sqrtf(h*(1.f/TOP))*(AIR_H-1),u=sqrtf(sat((mu-b)/(1.f-b)))*(AIR_X-1);
    const int x=min(int(u),AIR_X-2),y=min(int(v),AIR_H-2);
    const F4* at=table+y*AIR_X+x;
    const V a=mix3(color3(at[0]),color3(at[1]),u-x);
    const V c=mix3(color3(at[AIR_X]),color3(at[AIR_X+1]),u-x);
    return mix3(a,c,v-y);
}

// A group can cover three wavelengths or the fast RGB approximation. All coefficients are per km.
struct Gas {
    V rayleigh, extinction, scattering, absorption, soil;
};
SG Gas daylightGas(float turbidity) {
    const V aerosol=gray(.0044f*clampf(turbidity-.7f,.3f,12.f));
    return {molecular(),aerosol,aerosol*.908f,ozone(),vec(.12f,.14f,.10f)};
}
SG V opticalDepth(const Gas& gas,V column) {
    return gas.rayleigh*column.x + gas.extinction*column.y + gas.absorption*column.z;
}
SG V solarT(const F4* table,const Gas& gas,float h,float mu) {
    if(mu<horizonCos(fmaxf(0.f,h))) return gray(0.f);
    return transmittance(opticalDepth(gas,solarColumns(table,h,mu)));
}
SG float pathToGround(float h,float mu) {
    const float b=-(PLANET+h)*mu,q=h*(2.f*PLANET+h);
    return q/fmaxf(1.e-12f,b+sqrtf(fmaxf(0.f,b*b-q)));
}
SG float exponentialAverage(float x,float t) {
    return x<.001f?1.f-x*(.5f-x*(1.f/6.f)):(1.f-t)/x;
}
SG V exponentialAverage(V x,V t) {
    return vec(exponentialAverage(x.x,t.x),exponentialAverage(x.y,t.y),exponentialAverage(x.z,t.z));
}
} // namespace atmosphere
