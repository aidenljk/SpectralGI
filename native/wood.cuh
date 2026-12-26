#pragma once
// Directional return from long fibres below the interface. The
// dominant directions form a cone about the grain. Use the axial
// coordinate on the projected disk for both sampling and evaluation.
namespace wood {
constexpr unsigned U=0x56,VAxis=0x58;

// An exactly representable 24-bit integer in the surface-layer slot.
// Zero strength leaves an ordinary diffuse interface.
SG SurfaceLayer pack(V axis,unsigned strength) {
    if(!strength || dot3(axis,axis)<1.e-18f) return {};
    return {-float((strength<<16)|octEncode<8>(axis))};
}
// Inverse UV Jacobian, up to a common sign. Use unit axes so a
// pack's blend travels in the same direction on rectangular sprites.
SG SurfaceLayer map(V authored,V e1,V e2,float du1,float dv1,float du2,float dv2) {
    const unsigned amount=unsigned(255.f*sat(authored.x)+.5f);
    if(!amount || fabsf(du1*dv2-du2*dv1)<=1.e-12f) return {};
    const V u=unit(e1*dv2-e2*dv1),v=unit(e2*du1-e1*du2);
    return pack(u*clampf(authored.y,-1.f,1.f)+v*clampf(authored.z,-1.f,1.f),amount);
}
SG float share(SurfaceLayer layer) {
    return layer.grain()?float(unsigned(-layer.share)>>16)*(1.f/255.f):0.f;
}
SG V axis(SurfaceLayer layer,V n) {
    const V fibre=octDecode<8>(unsigned(-layer.share));
    const V t=fibre-n*dot3(fibre,n);
    return dot3(t,t)>1.e-8f?unit(t):frameOf(n).t;
}

struct Cone { float share,shape; };
SG float width(float alpha) { return .08f+.17f*sqrtf(sat(alpha)); }
SG float chord(float x) { return sqrtf(sat(1.f-x*x)); }

// Reflect the two tails at +/-1. The folded density remains symmetric
// in x,y and integrates to one for every fixed outgoing direction.
SG float density(float x,float y,float w) {
    const float d=sat(1.f-fabsf(x+y)/w)+sat(1.f-(2.f-fabsf(x-y))/w);
    return d/w;
}
SG Cone evaluate(const Bsdf& m,V wo,V wi,float& pdf) {
    const V t=axis(m.layer,m.ns);
    const float x=clampf(dot3(wo,t),-1.f,1.f),y=clampf(dot3(wi,t),-1.f,1.f);
    const float d=density(x,y,width(m.alpha))*(.5f*PI);
    const float r=fmaxf(1.e-6f,chord(y)),f=share(m.layer);
    // pdf already contains (1 - specular probability) * cos / pi.
    pdf*=1.f+f*(d/r-1.f);
    // The larger chord bounds the integral in both directions.
    return {f,d/fmaxf(r,chord(x))};
}
SG V sample(const Bsdf& m,V wo,float u,float v) {
    const V t=axis(m.layer,m.ns);
    const float a=u<.5f?sqrtf(2.f*u)-1.f:1.f-sqrtf(2.f*(1.f-u));
    const float p=a*width(m.alpha)-dot3(wo,t);
    const float x=p>1.f?2.f-p:p< -1.f?-2.f-p:p;
    const float r=chord(x),y=2.f*v-1.f;
    return t*x+cross3(m.ns,t)*(r*y)+m.ns*(r*chord(y));
}
} // namespace wood
