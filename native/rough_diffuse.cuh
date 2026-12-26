#pragma once
// Rough diffuse reflection under a GGX dielectric. The signed azimuthal
// term and a reciprocal multibounce return follow Portsmouth, Kutz & Hill
// (EON, JCGT 2025). Here the angular measure is the light admitted by
// this interface, so the coefficients depend on its index and width.
// See docs/materials.md and the integration in fresnel_lut.h.
namespace substrate {
struct Response {
    float F,single,multiple,loss,reusable;

    __host__ __device__ float diffuse(float rho) const {
        return rho*(single+rho*multiple/(1.f-rho*loss));
    }
};

// The same directional boundary factors occur on both sides. With white
// pigment the integrated return is T(v), leaving 1-T(v) for GGX. The
// pigment absorption is applied again on every additional encounter.
SG_OPTICAL Response evaluate(float f0,float host,float alpha,float nv,float nl,
                             float vh,float tangent,bool reuse=false,wood::Cone grain={}) {
    using namespace boundaryLut;
    const float eta=relative(f0,host);
    const float a=clampf(alpha,Minimum*Minimum,1.f);
    const float y=yIndex(a),z=zIndex(eta);
    const Energy v=energy(xIndex(sat(nv),a,eta),y,z);
    const Energy l=energy(nl<0.f?float(Cosines):xIndex(sat(nl),a,eta),y,z);
    const float r=sqrtf(a),A=1.f/(1.f+r*v.peak),B=r*A;
    const float q=B*v.average;
    const float pair=v.transmission*l.transmission;
    if(nl<0.f) {
        // Exact hemispherical average for constant incident radiance.
        const float lost=B*v.loss;
        return {0.f,pair*(1.f-lost),pair*(1.f-q)*lost,q,0.f};
    }
    const float g=tangent>0.f?tangent/fmaxf(1.e-7f,fmaxf(nv,nl)):fmaxf(-1.f,tangent);
    const float single=pair*A*(1.f+r*g);
    const float multi=pair*(1.f-q)*B*v.loss*l.loss/fmaxf(1.e-7f,v.average);
    if(grain.share>0.f) {
        // The LUT stores T(v)/sqrt(mean T). Undo the normalization
        // on the fibre return. Its cosine integral is bounded by T(v).
        const float root=energy(float(Cosines),y,z).transmission;
        const float fibre=grain.shape*pair*root*root;
        return {fresnel(vh,eta),single+grain.share*(fibre-single),multi*(1.f-grain.share),q,0.f};
    }
    float base=0.f;
    if(reuse) {
        // Only this nonnegative, separable part can be reconnected by
        // the current GI reservoir. The walk keeps the remainder.
        const float lower=energy(float(Cosines),y,z).loss;
        base=lower*coupling(nv)*l.transmission*A*(1.f-r*sqrtf(sat(1.f-nl*nl)));
    }
    return {fresnel(vh,eta),single,multi,q,base};
}
} // namespace substrate
