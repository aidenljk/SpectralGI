#pragma once
#include "optics.cuh"

// A water collision that follows a delta chain or another collision
// cannot be sampled by the surface connection technique. Integrate
// those photons on the visible segment unless the path's wavelengths
// are still being reconnected at a (yet unknown) common vertex.
namespace waterBeam {

enum Estimate { Other, Point, Segment };
SG Estimate estimate(bool primary,bool bent,bool fromSurface,bool reconnecting,
                     bool cameraBeam,bool secondaryBeam) {
    if(!bent && primary) return cameraBeam?Segment:Other;
    if(!bent && fromSurface) return Other;
    return secondaryBeam && !reconnecting?Segment:Point;
}

// A slice is a cylinder of height <= R, radius sqrt(3)/2 R. The
// midpoint's radius-R ball covers it, so eight hash buckets suffice.
// A half-open partition prevents duplicate contributions on seams.
struct Schedule {
    int slices,queries;
    float step,stride;
};
SG Schedule schedule(float end,float radius) {
    const int n=max(1,int(ceilf(end/radius))), k=min(6,n);
    return {n,k,end/float(n),float(n)/float(k)};
}

// Systematic sampling, one offset for the segment. Every slice has
// inclusion probability 1/stride. The estimate uses its reciprocal.
SG int choose(const Schedule& s,int j,float u) {
    return s.queries==s.slices?j:min(s.slices-1,int((float(j)+u)*s.stride));
}
SG int locate(const Schedule& s,float t) {
    return min(s.slices-1,int(t/s.step));
}

} // namespace waterBeam
