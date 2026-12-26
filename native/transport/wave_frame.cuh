#pragma once
// A reciprocal normal map for a smooth dielectric. A facet can send an
// ordinary mirror ray below the triangle, or see the back of an incoming
// ray at grazing angles. Rejecting those pairs creates dark bands. A
// fallback to the triangle generally chooses a different normal in reverse.
//
// Use a bijection between the triangle and facet hemispheres on BOTH sides
// of Snell's law. Preserve directions outside narrow strips at the horizon.
// Along the common tangent of both planes (y), keep direction unchanged.
// Inside the strips, transform the projected coordinate x on the chord of
// the unit disk at that y. Then H = d x'/d x is the projected-solid-angle
// Jacobian, including the cosine. Its ratio transports the light adjoint.
namespace waveFrame {
constexpr float WIDTH=3.f;
constexpr float MIN_COS=.8f;
SG V normal(V g,V n) {
    // Limit only extreme disagreement with the tessellated surface.
    // Symmetric under simultaneous reversal of the two normals.
    // Past the onset, bound the projected-area ratio continuously
    // with unit derivative at the join. This is rare on water but a
    // scripted impact can generate arbitrarily large slopes.
    const float c=dot3(g,n);
    if(c>=MIN_COS) return n;
    const float d=MIN_COS-c;
    return unit(n+g*(2.f*d*d/(.08f+d)));
}
SG bool ordinary(V w,V g,V n) {
    const float cu=dot3(g,n)*dot3(w,g);
    return cu>=WIDTH*fabsf(dot3(w,n)-cu);
}

// In the (t,g) plane the normals differ by alpha. Between the tangent
// and beta=atan(WIDTH*tan(alpha)), map z=1-cos(theta) to z'=A*z/(1+B*z).
// Match value R*k and slope D to the unchanged physical direction at
// k=1-cos(beta). The forms below retain precision for milliradian slopes.
// Inverse uses the same strip and the analytic inverse of the rational map.
template<bool Inverse,bool Measure=false>
SG V map(V w,V g,V n,float& H) {
    const float c=dot3(g,n),u=dot3(w,g),v=dot3(w,n);
    const float cu=c*u;
    if(cu>=WIDTH*fabsf(v-cu)) {
        if constexpr(Measure) H=u>0.f?v/u:1.f;
        return w;
    }
    const V shift=cross3(cross3(g,n),g);
    const float s2=dot3(shift,shift);
    if(!(s2>1.e-14f)) {
        if constexpr(Measure) H=1.f;
        return w;
    }
    const float inv=rsqrtf(s2),s=s2*inv;
    const V t=shift*inv;
    const float x=dot3(t,w),sign=x<0.f?-1.f:1.f;
    const float r=sqrtf(x*x+u*u);
    if(!(r>0.f)) {
        if constexpr(Measure) H=1.f;
        return w;
    }
    const float m=sqrtf(c*c+WIDTH*WIDTH*s2);
    const float k=WIDTH*WIDTH*s2/(m*(m+c));
    const float R=1.f+(c/(1.f+c)+sign*WIDTH)*(m+c)/(WIDTH*WIDTH);
    const float D=c*(1.f+sign/WIDTH);
    const float P=R/D,A=P*R,B=(P-1.f)/k;
    const float along=Inverse?sign*(c*x-s*u):fabsf(x);
    const float h=Inverse?v:u;
    const float z=along>=0.f?h*h/(r*(r+along)):1.f-along/r;
    if constexpr(Measure) {
        const float q=1.f+B*z;
        H=A/(q*q);
        return w;
    }
    const float l=Inverse?z/(A-B*z):A*z/(1.f+B*z);
    const float X=sign*r*(1.f-l),U=r*sqrtf(fmaxf(0.f,l*(2.f-l)));
    if constexpr(Inverse) return w+t*(X-x)+g*(U-u);
    return w+t*(c*X+s*U-x)+g*(c*U-s*X-u);
}
SG float projected(V w,V g,V n) {
    float H;
    map<false,true>(w,g,n,H);
    return H;
}
// Reciprocal correction for flux carried in the incident direction.
// Evaluate both projected measures in the same oriented frame. A
// radiance walk uses Snell's eta^2 instead, including near the horizon.
SG float adjoint(V incident,V outgoing,V g,V n) {
    const V next=dot3(outgoing,g)>0.f?outgoing:-outgoing;
    return projected(-incident,g,n)/projected(next,g,n);
}
SG V toFacet(V w,V g,V n) {
    float unused;
    return map<false>(w,g,n,unused);
}
SG V toFace(V w,V g,V n) {
    float unused;
    return map<true>(w,g,n,unused);
}
SG Interface solve(V in,V g,V n,float ni,float nt) {
    Interface f=solveInterface(-toFacet(-in,g,n),n,ni,nt);
    f.reflected=toFace(f.reflected,g,n);
    if(f.fresnel<1.f) f.refracted=-toFace(-f.refracted,g,n);
    return f;
}
}
