#pragma once
#include "../optics.cuh"
#include "../shared.h"

// Geometric equivalence classes of refracting paths. Membership must be
// symmetric in the choice of hero wavelength. Never tie two surfaces
// together merely because their ray distances agree within a tolerance.
namespace reconDomain {
struct Facet {
    unsigned instance,primitive;
};
SG bool same(Facet a,unsigned i,unsigned p) { return a.instance==i && a.primitive==p; }

SG float horizontal(const Quad& q,unsigned primitive,float y) {
    const Vertex &a=q.v[0],&b=q.v[1+(primitive&1)],&c=q.v[2+(primitive&1)];
    if(a.y!=y || b.y!=y || c.y!=y) return 0.f;
    return (b.z-a.z)*(c.x-a.x)-(b.x-a.x)*(c.z-a.z);
}

// Same instance, hence identical transform. Within that instance group
// only coplanar horizontal water faces with the same orientation, optical
// material and neighbouring medium. Other triangles pair only with self.
SG bool commonPlane(const Quad& a,unsigned i,const Quad& b,unsigned j) {
    if(a.material!=b.material) return false;
    const float y=a.v[0].y;
    const float u=horizontal(a,i,y),v=horizontal(b,j,y);
    return (u>0.f && v>0.f) || (u<0.f && v<0.f);
}

} // namespace reconDomain
