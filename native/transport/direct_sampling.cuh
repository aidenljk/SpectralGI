#pragma once
// Equiangular sampling (Kulla & Fajardo 2012) on o + t d, a <= t <= b.
// D is the perpendicular lamp distance. Interpolating the two unit
// endpoint directions by angle gives a barycentric position on the
// segment. This avoids differences of nearly equal atan2 values and
// evaluating tan close to a pole, even for collinear lamps behind o.
struct Equi {
    float tc,D,a,b,ra,rb,range;
};
SG Equi equiSetup(V o,V d,V y,float a,float b) {
    const V r=y-o, normal=cross3(d,r);
    const float tc=dot3(r,d);
    const float D2=fmaxf(dot3(normal,normal),1.e-8f), D=sqrtf(D2);
    const float A=a-tc,B=b-tc;
    const float range=atan2f(D*(b-a),D2+A*B);
    return {tc,D,a,b,sqrtf(D2+A*A),sqrtf(D2+B*B),range};
}
SG float equiSample(const Equi& e,float u) {
    if(u<=0.f) return e.a;
    if(u>=1.f) return e.b;
    const float left=u*e.range,right=(1.f-u)*e.range;
    if(e.tc>=e.a && e.tc<=e.b) {
        // The arc can approach pi. Rotate from the nearer angular
        // endpoint by at most pi/2. The denominator is a sum of
        // non-negative terms, even on the centre line.
        float s,c;
        const bool front=u<.5f;
        sincosf(front?left:right,&s,&c);
        const float h=(front?e.tc-e.a:e.b-e.tc);
        const float denom=e.D*c+h*s;
        const float sign=front?-1.f:1.f;
        const float t=e.tc+sign*e.D*(h*c-e.D*s)/denom;
        return clampf(t,e.a,e.b);
    }
    // Both ends are on the same side of the closest approach.
    // Use the sine rule, measuring from the nearer endpoint to
    // avoid subtracting two very large, almost equal distances.
    const float sa=sinf(right),sb=sinf(left);
    const float l=sa*e.rb, r=sb*e.ra;
    if(!(l+r>0.f)) return e.a;
    return l>=r?e.a+(e.b-e.a)*(r/(l+r)):e.b-(e.b-e.a)*(l/(l+r));
}
SG float equiPdf(const Equi& e,float t) {
    const float x=t-e.tc;
    return e.range>0.f?e.D/(e.range*(e.D*e.D+x*x)):0.f;
}

// Light, phase / BSDF and equiangular densities can be in very
// different units before conversion to a common measure. Squaring
// tiny densities loses a strategy. Large density ratios can overflow
// even when all three converted inputs are finite.
SG float misWeight3(float a,float b,float c) {
    const float m=fmaxf(a,fmaxf(b,c));
    if(m>1.e19f || m<1.e-18f) {
        if(!(m>0.f)) return 0.f;
        if(m>3.40282346e38f) {
            const float n=float(a==m)+float(b==m)+float(c==m);
            return a==m?1.f/n:0.f;
        }
        // A reciprocal of a large finite float can itself flush to
        // zero on the GPU. A common factor cancels in the ratio.
        const float scale=m>1.e19f?1.e-20f:1.e30f;
        a*=scale; b*=scale; c*=scale;
    }
    a*=a; b*=b; c*=c;
    return a/(a+b+c);
}
SG float misWeight(float a,float b) { return misWeight3(a,b,0.f); }
