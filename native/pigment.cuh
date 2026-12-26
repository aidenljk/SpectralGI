#pragma once
// Diffuse reflectance under illuminant E. A measured sample by itself
// generally has a different colour to the target atlas texel. Use the
// largest possible amount whose complementary colour is still in gamut.
namespace pigment {
struct Reference { V rgb, lower, upper; };
#include "pigment_data.h"
constexpr unsigned Count=sizeof(references)/sizeof(*references);
static_assert(Count==31,"the material word carries a 5-bit pigment ID");

SG float at(unsigned index,float nm) {
    const float u=clampf(nm-LAMBDA_MIN,0.f,LAMBDA_MAX-LAMBDA_MIN);
    const auto i=min(469u,unsigned(u));
    const auto* row=sampleCodes[index];
    const float a=row[i],b=row[i+1];
    return (a+(b-a)*(u-i))*(1.f/65535.f);
}

// Let C=M+d be the texel and M the signed reference RGB. Choose the
// smallest t for which M+d/t is in [0,1]^3. A zero reciprocal means
// that half-space cannot bind, even for an out-of-gamut measurement.
SG float remainder(const Reference& m,V delta) {
    return sat(fmaxf(maximum(delta*m.upper),maximum((-delta)*m.lower)));
}
SG_OPTICAL SP match(const float* table,V color,const Wavelengths w,unsigned index) {
    const auto& m=references[index];
    const V d=vec(sat(color.x),sat(color.y),sat(color.z))-m.rgb;
    const float t=remainder(m,d);
    const V base=m.rgb+d*(1.f/fmaxf(t,1.e-12f));
    const SP correction=albedoSpectrum(table,base,w);
    SP result;
    for(int i=0;i<NW;++i) {
        const float sample=at(index,w.l[i]);
        result.v[i]=sat(sample+(correction.v[i]-sample)*t);
    }
    return result;
}
SG SP spectrum(const float* table,V color,const Wavelengths& w,unsigned id) {
    return id-1u<Count?match(table,color,w,id-1u):albedoSpectrum(table,color,w);
}
} // namespace pigment
