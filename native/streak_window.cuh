#pragma once

namespace precipitation {
// Reproject a moving sphere through a plane-parallel window. The camera is
// at zero, g points towards it, v is in blocks/s, n is glass/air. Both ends
// are in air. The returned vectors use the same pinhole projection as an
// unobstructed particle, including shutter motion and projected area.
struct WindowImage {
    V air,glass;             // displacement per metre along the window normal
    V relative,velocity;     // virtual source for the camera
};

SG WindowImage projectWindow(V rel,V v,V g,float thickness,float n) {
    const float h=-dot3(rel,g),a=h-thickness;
    const V side=rel+g*h;
    const float t=slabTangent(sqrtf(dot3(side,side)),a,thickness,n);
    const float m=n*n-1.f;
    const float q=n*n+m*t*t,r=sqrtf(q);
    // The endpoint map for the two-component air slope s is
    // side = s * (a + thickness/r). Its two singular values are
    // F (transverse) and G (radial). This form works on axis too.
    const float F=a+thickness/r,G=a+thickness*n*n/(q*r);
    const V s=side*(1.f/F),air=s-g;
    // Differentiate side with respect to time and invert the rank-one
    // update. A multiple of the line of sight cancels in the projection.
    const float va=-dot3(v,g);
    const V b=v-air*va;
    const V ds=(b+s*(dot3(b,s)*(thickness*m/(q*r*G))))*(1.f/F);
    // The virtual distance squared is exactly 1/slabSpread. Preserve
    // apparent solid angle with an equal-area circular footprint.
    const float scale=sqrtf(F*G);
    return {air,s*(1.f/r)-g,air*scale,ds*scale};
}
} // namespace precipitation
