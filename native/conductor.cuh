#pragma once
#include "optics.cuh"
#include "material_tables.cuh"

// GGX with correlated Smith masking. The table is indexed by perceptual roughness and sqrt(cosine).
// E is the directional albedo of the single-scattering lobe at unit Fresnel. Store 1-E for accuracy.
SG float interpolateLoss(int row,float cosine) {
    const float x=sqrtf(sat(cosine))*LOSS_GRID;
    const int i=min(int(x),LOSS_GRID-1);
    const int at=row*(LOSS_GRID+1)+i;
    return ggxLoss[at]+(ggxLoss[at+1]-ggxLoss[at])*(x-i);
}
struct MultiScatter { float value, meanLoss; };
SG MultiScatter multipleScattering(float alpha,float nv,float nl) {
    const float a=sqrtf(sat(alpha))*LOSS_GRID;
    const int i=min(int(a),LOSS_GRID-1);
    const float t=a-i;
    const float lv=interpolateLoss(i,nv)*(1.f-t)+interpolateLoss(i+1,nv)*t;
    const float ll=interpolateLoss(i,nl)*(1.f-t)+interpolateLoss(i+1,nl)*t;
    const float avg=ggxMeanLoss[i]*(1.f-t)+ggxMeanLoss[i+1]*t;
    // Symmetric in the two directions before the projected cosine. Kulla and Conty (2017).
    return {lv*ll*nl/(PI*fmaxf(avg,1e-8f)),avg};
}
SG float multiWeight(float favg,float loss) {
    // A multiple-scattering path reflects at least twice. Sum the geometric tail after that.
    return favg*favg*(1.f-loss)/fmaxf(1.f-favg*loss,1e-6f);
}
SG float schlickAverage(float f0) { return f0+(1.f-f0)*(1.f/21.f); }
SG V rgbEntry(const float* table,int i) { return vec(table[i],table[i+1],table[i+2]); }
SG V labMetal(int id) { return rgbEntry(conductorRGB,3*((id-230)*(METAL_ANGLES+1)+METAL_ANGLES)); }
SG V conductorTint(int id,V f0) {
    V base=labMetal(id);
    return vec(sat(f0.x/base.x),sat(f0.y/base.y),sat(f0.z/base.z));
}
SG int conductorHost(unsigned medium) {
    return medium==3?1:medium==6?3:medium?2:0;
}
SG V angularMetal(int id,V tint,float c,unsigned medium=0) {
    const float x=sat(c)*METAL_ANGLES;
    const int row=8*conductorHost(medium)+id-230;
    const int i=min(int(x),METAL_ANGLES-1), at=3*(row*(METAL_ANGLES+1)+i);
    return tint*mix3(rgbEntry(conductorRGB,at),rgbEntry(conductorRGB,at+3),x-i);
}
// Optical constants at a continuous wavelength in nm. z is cosine-weighted Fresnel, used only by the rough tail.
SG V opticalConstants(int id,float lambda) {
    const float x=clampf((lambda-360.f)*(1.f/METAL_STEP),0.f,float(METAL_SAMPLES-1));
    const int i=min(int(x),METAL_SAMPLES-2), at=3*((id-230)*METAL_SAMPLES+i);
    return mix3(rgbEntry(conductorOptics,at),rgbEntry(conductorOptics,at+3),x-i);
}
SG float conductorFresnel(float c,float n,float k) {
    if(k==0.f && n==1.f) return 0.f;
    if(c<=0.f) return 1.f;
    const float c2=c*c, s2=1.f-c2;
    const float u=n*n-k*k-s2;
    const float v=sqrtf(u*u+4.f*n*n*k*k);
    const float t=2.f*c*sqrtf(fmaxf(0.f,.5f*(v+u)));
    const float rs=(v+c2-t)/(v+c2+t);
    const float p=v*c2+s2*s2;
    return sat(.5f*rs*(1.f+(p-t*s2)/(p+t*s2)));
}

// F0 alone does not specify n and k. For artist-defined metals take the
// midpoint of Gulbrandsen's edge-tint range (JCGT 2014) when immersed.
// LabPBR 230..237 always use the measured data instead.
SG V artisticConstants(float f) {
    const float r=clampf(f,0.f,.9999f);
    const float x=sqrtf(r);
    const float n=.5f*((1.f-r)/(1.f+r)+(1.f+x)/(1.f-x));
    const float k2=(r*(n+1.f)*(n+1.f)-(n-1.f)*(n-1.f))/(1.f-r);
    return vec(n,sqrtf(fmaxf(0.f,k2)),0.f);
}
// Gauss-Legendre integration of 2c F(c) for an arbitrary exterior index.
// Only the small multiple-reflection tail needs this quadrature.
SG float conductorMean(float n,float k) {
    return .236926885f*(.046910077f*conductorFresnel(.046910077f,n,k)+.953089923f*conductorFresnel(.953089923f,n,k))+
           .478628670f*(.230765345f*conductorFresnel(.230765345f,n,k)+.769234655f*conductorFresnel(.769234655f,n,k))+
           .284444444f*conductorFresnel(.5f,n,k);
}
SG_OPTICAL float metalInMedium(V nk,float host,float c,float spec,MultiScatter ms,float tint) {
    const float n=nk.x/host,k=nk.y/host;
    const float f=tint*conductorFresnel(c,n,k);
    const float avg=tint*conductorMean(n,k);
    return spec*f+ms.value*multiWeight(avg,ms.meanLoss);
}
