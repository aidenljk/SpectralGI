#pragma once
#include "../optics.cuh"

namespace sea {
// Wind sea for a sheltered Minecraft coast. Inputs are metres, seconds
// and radians. Pressure and currents are not simulated. The reference
// depth sets dispersion, the local fetch mask is applied after synthesis.
constexpr float GRAVITY=9.80665f,CAPILLARITY=7.25e-5f,DEPTH=4.f,FETCH=3650.f;
constexpr double LOOP=86400.0;
constexpr double TWO_PI=6.2831853071795864769;
SG float fourth(float x) { x*=x; return x*x; }
SG float partition(int band,float k) {
    // Complementary windows partition *power*, not amplitude. Independent
    // mode phases on neighbouring grids must not double their overlap.
    const float u=k*(1.f/(2.f*PI));
    float low=band?smooth01((u*period(band-1)-25.f)/15.f):1.f;
    return low*(1.f-smooth01((u*period(band)-25.f)/15.f));
}
SG float spreading(float cosine,float ratio) {
    // Normalized cos^(2s)(theta/2) lobes. Long and short waves have
    // broader angular support than those at the spectral peak.
    float t=sat(.5f+.5f*cosine);
    float wide=t*t*(16.f/6.f),narrow=fourth(t*t)*(65536.f/12870.f);
    float a=fabsf(logf(ratio));
    float weight=.18f+.82f*smooth01(a*1.35f);
    return (narrow+(wide-narrow)*weight)*(.5f/PI);
}
struct Density { float energy,omega; };
SG Density density(float k,float cosine,float wind) {
    const float speed=clampf(wind,1.f,28.f);
    const float peak=22.f*cbrtf(GRAVITY*GRAVITY/(speed*FETCH));
    const float alpha=.076f*powf(speed*speed/(GRAVITY*FETCH),.22f);
    const float kd=k*DEPTH,t=tanhf(kd);
    const float q=(GRAVITY+CAPILLARITY*k*k)*k;
    const float omega=sqrtf(t*q);
    const float dw=(t*(GRAVITY+3.f*CAPILLARITY*k*k)+DEPTH*(1.f-t*t)*q)*(.5f/omega);
    const float x=omega/peak;
    const float r=(x-1.f)/(x<1.f?.07f:.09f);
    const float boost=expf(1.19392247f*expf(-.5f*r*r));  // gamma = 3.3
    const float S=alpha*GRAVITY*GRAVITY*boost*expf(-1.25f*fourth(1.f/x))/(omega*fourth(omega));
    const float phi=kd>12.f?1.f:t*t/(1.f+2.f*kd/sinhf(2.f*kd));
    // A finite fetch with obstacles damps short chop. This roll-off also
    // bounds curvature at the highest modelled spatial frequencies.
    const float tail=k*GRAVITY/(1.8f*peak*peak);
    return {S*phi*spreading(cosine,x)*dw/(k*(1.f+tail*tail)),omega};
}
SG float splineGain(int k) {
    const float t=k*(PI/N);
    return k==0?1.f:fourth(t/sinf(t));
}
SG F4 mode(Wind wind,int layer,int x,int z) {
    const int band=min(layer,BANDS-1);
    const int i=x<N/2?x:x-N,j=z<N/2?z:z-N;
    const float length=sqrtf(float(i*i+j*j));
    if(length<.5f || length>=40.f) return {};
    const float step=(2.f*PI)/period(band), k=step*length;
    const float weight=partition(band,k);
    if(weight<=0.f) return {};
    const Density d=density(k,(wind.x*i+wind.z*j)/length,wind.speed);
    if(!(d.energy>0.f)) return {};
    const float control=splineGain(i)*splineGain(j);
    const float gate=layer==BANDS?smooth01(2.f*(1.f-k/(PI*max(1,wind.rate)))):1.f;
    // A real projection of signed travelling modes. Box-Muller generates
    // two independent N(0,1) variates. E[Re(a exp(i phase))^2] equals
    // spectral density times cell area, with no conjugate pair factor.
    const unsigned key=unsigned(band*CELLS+z*N+x);
    float u=(float(hash32(key^0x61b7f353u)>>9)+.5f)*(1.f/8388608.f);
    float a=float(hash32(key^0xf0824b51u)>>8)*(2.f*PI/16777216.f);
    float gain=wind.scale*smooth01(wind.speed*.4f)*.59f*gate;
    float amplitude=step*gain*sqrtf(-2.f*logf(u)*d.energy*weight);
    float s,c;
    sincosf(a,&s,&c);
    // Quantize the number of cycles in a day, not the time at which
    // they are evaluated. Speeds change power continuously, never phase.
    const float cycles=floorf(d.omega*float(LOOP/TWO_PI)+.5f);
    return {control*amplitude*c,control*amplitude*s,cycles,amplitude};
}
SG F4 evolve(F4 m,double seconds) {
    if(m.z==0.f) return {};
    const double cycles=double(seconds)*(double(m.z)/LOOP);
    const float phase=float((cycles-floor(cycles))*TWO_PI);
    float s,c;
    sincosf(phase,&s,&c);
    return {m.x*c+m.y*s,m.y*c-m.x*s,0.f,0.f};
}
} // namespace sea
