#pragma once
// Next-event sampling from inside a solid block or under water. Pick an exit orientation
// after sampling the actual air-side disc. The shadow walk verifies the
// chosen face. A tilted prism, a rough interface or a second bend stays
// with the BSDF strategy.
namespace solarExit {
SG bool solid(unsigned m) { return kind(m)==1 || kind(m)==2 || kind(m)==6; }
SG bool aligned(V n) {
    return fmaxf(fmaxf(fabsf(n.x),fabsf(n.y)),fabsf(n.z))>1.f-1.e-6f;
}

struct Sample { V inside; float mass,jacobian,probability; };
// Water is mostly entered through the top, even at grazing incidence.
// Bias the proposal towards it. A dry cell sunward of a wet one can be
// a waterfall, an aquarium edge or a bank. This hint only allocates work.
SG float wallShare(const SurfaceGrid& grid,V p,V air,V normal) {
    const float reach=air.x*air.x+air.z*air.z;
    if(reach<1.e-8f) return .125f;
    const int at=columnAt(grid,p);
    if(at<0 || grid.columns[at].water<p.y-.05f)
        return fabsf(normal.y)<.5f && dot3(normal,normal)>.5f?.5f:.03125f;
    const int nearBlock=columnAt(grid,p+air*(2.f*rsqrtf(reach)));
    if(nearBlock<0) return .125f;
    const auto edge=grid.columns[nearBlock];
    return edge.water<p.y && edge.solid<p.y+.25f?.5f:.0078125f;
}
SG Sample water(V external,unsigned medium,int band,float u,float share) {
    const float x=fabsf(external.x),y=fabsf(external.y),z=fabsf(external.z);
    const float side=share*(x+z)/(x+y+z);
    V axis=vec(0,copysignf(1.f,external.y),0);
    float probability=1.f-side;
    if(u<side || (share>0.f && y==0.f)) {
        const bool alongX=(y==0.f?u:u/side)*(x+z)<x;
        axis=alongX?vec(copysignf(1.f,external.x),0,0):vec(0,0,copysignf(1.f,external.z));
        probability=(y==0.f?1.f:side)*(alongX?x:z)/(x+z);
    }
    const float ci=dot3(axis,external);
    const float n=indexOf(medium,band);
    const Interface f=solveInterface(-external,axis,1.f,n);
    const float ct=-dot3(f.refracted,axis);
    const float jac=ci/(n*n*ct);
    const float flux=(1.f-f.fresnel)*ci/ct;
    return {-f.refracted,probability>0.f?flux/probability:0.f,jac,probability};
}
SG Sample draw(V external,unsigned medium,int band,float u) {
    const V w=vec(fabsf(external.x),fabsf(external.y),fabsf(external.z));
    const float total=w.x+w.y+w.z;
    const float t=u*total;
    const V axis=t<w.x?vec(copysignf(1.f,external.x),0,0):
                 t<w.x+w.y?vec(0,copysignf(1.f,external.y),0):vec(0,0,copysignf(1.f,external.z));
    const float ci=dot3(axis,external);
    const float n=indexOf(medium,band);
    const Interface f=solveInterface(-external,axis,1.f,n);
    const float ct=-dot3(f.refracted,axis);
    // d omega_in / d omega_air = ci/(n^2 ct). Radiance divided
    // by n^2 is invariant. p(axis) = ci / total cancels ci exactly.
    return {-f.refracted,(1.f-f.fresnel)*total/ct,ci/(n*n*ct),ci/total};
}
SG bool waterFace(V normal) {
    return fabsf(normal.y)>.35f || aligned(normal);
}
SG bool accepts(V outward,V inside,V external,unsigned medium) {
    // Keep the live wave approximation for the upper sheet. A vertical
    // wall can only be sampled through its own Snell map.
    if(kind(medium)==3 && fabsf(outward.y)>.35f)
        outward=vec(0,copysignf(1.f,outward.y),0);
    if(!aligned(outward)) return false;
    // Snell's tangential equality leaves a vector parallel to the chosen
    // normal. Using the central index to identify it is safe across bands:
    // the axial term is at least n-1, the residual below 0.005.
    V difference=inside*indexOf(medium,1)-external;
    return dot3(difference,outward)>.25f;
}

// A shared water-to-solid face can start a parallel cover. The two
// refractions preserve the same end-to-end Snell map as water to air.
// Keep this guard identical on the eye and visibility paths.
SG bool cover(unsigned contact,Boundary b,V face) {
    return contact && kind(b.from)==3 && solid(b.to) && aligned(face);
}
} // namespace solarExit

// At the lake bed or at a suspended particle, the next volume vertex
// has a narrow forward peak around the refracted sun. Draw a disc
// direction and an exit axis s first. Both proposals carry s, so the joint PDF is
// p(s) [(1-a) p_scatter(w) + a p_phase(w|s)] for the first step.
// For more particles multiply by another conditional mixture at each
// step. The disc variate is still drawn just once. A boundary crossing
// ends the run. The next water collision uses exactly that solar sample.
// Every other path simply integrates over the auxiliary direction s.
namespace forwardWater {
constexpr float share=.10f;
SG V rates(V sigma,V sun,V dir,float reach) {
    if(!(sun.y>0.f && reach>.0005f)) return sigma;
    const V d=dir-sun;
    // Use a shorter exponential only in the angular core of the next
    // particle's phase function. An extra optical thickness of at most
    // 0.48 bounds the weight of a surviving segment by exp(0.48).
    const float focus=fmaxf(0.f,1.f-110.f*dot3(d,d));
    const float tilt=.48f*focus*focus;
    const float optical=reach*maximum(sigma);
    return sigma*(1.f+fminf(32.f,tilt/fmaxf(optical,1.e-20f)));
}
SG float density(V sunDir,V wi,float bsdf) {
    if(!(sunDir.y>0.f)) return bsdf;
    const float particle=aquatic::particleDensity(sat(.25f*dot3(sunDir-wi,sunDir-wi)));
    return (1.f-share)*bsdf+share*particle;
}
SG V sample(V sunDir,unsigned& seed) {
    return aquatic::sample(sunDir,0.f,seed);
}
} // namespace forwardWater
