#pragma once
#include "optics.cuh"

namespace photonQuery {
// The standard eight neighbours cover a sphere with radius <= half
// the grid spacing. Only visit the linked lists that meet the sphere.
// In cell coordinates include slack for the origin subtraction, segment
// projection and floating point grid addresses. A candidate photon still
// has to pass the original world-space disk/slice and cell identity tests.
SG float paddedRadius2(float radius,float scale,V p,V origin,float end=0.f) {
    const float bound=fmaxf(fmaxf(fabsf(p.x),fabsf(p.y)),fabsf(p.z))+
                      fmaxf(fmaxf(fabsf(origin.x),fabsf(origin.y)),fabsf(origin.z))+end;
    const float r=radius*scale+4.e-6f*(1.f+bound*scale);
    return r*r;
}
SG bool touches(V point,int x,int y,int z,float radius2) {
    const float dx=fmaxf(0.f,fabsf(point.x-(float(x)+.5f))-.5f);
    const float dy=fmaxf(0.f,fabsf(point.y-(float(y)+.5f))-.5f);
    const float dz=fmaxf(0.f,fabsf(point.z-(float(z)+.5f))-.5f);
    return dx*dx+dy*dy+dz*dz<=radius2;
}
// Project the cell onto the geometric normal. The accepted slab thickness
// is the one in bidir::onMergeDisk, in grid units. This rejects a full
// layer of cells on most axis-aligned Minecraft surfaces.
SG bool meetsPlane(V point,int x,int y,int z,V n,float slack) {
    const V d=vec(float(x)+.5f,float(y)+.5f,float(z)+.5f)-point;
    const float extent=.5f*(fabsf(n.x)+fabsf(n.y)+fabsf(n.z));
    return fabsf(dot3(d,n))<=extent+slack;
}

} // namespace photonQuery
