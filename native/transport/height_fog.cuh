#pragma once
// Piecewise homogeneous and exponential height fog. Distance is measured
// in blocks and optical depth is dimensionless. A ray crosses the base
// plane at most once. The same integrals serve free flight, visibility
// and the competing MIS densities on eye and light paths.
namespace heightFog {
struct Column {
    float offset,dy;       // height above the base at distance t is offset + dy*t
    float scale,density;   // e-folding distance and extinction at the base
};
constexpr float cutoff=9.2f;   // preserve the finite volume in existing scenes
constexpr float miss=1.e30f;

SG bool clipTop(Column c,float& a,float& b) {
    const float h=cutoff*c.scale-c.offset;
    if(c.dy>0.f) b=fminf(b,h/c.dy);
    else if(c.dy<0.f) a=fmaxf(a,h/c.dy);
    else if(h<=0.f) return false;
    return b>a;
}
SG float seam(Column c,float a,float b) {
    if(c.dy!=0.f) {
        const float x=-c.offset/c.dy;
        if(x>a && x<b) return x;
    }
    return b;
}

// Within one piece the density at normalized distance u is rho0 exp(-q u).
// The short expansion avoids division by a vanishing q at the horizon.
struct Piece { float depth,q; };
SG Piece piece(Column c,float a,float b) {
    const float h0=fmaf(c.dy,a,c.offset),h1=fmaf(c.dy,b,c.offset);
    const float dense=c.density*(b-a);
    // A rounded base-plane intersection can lie just across the plane.
    // Classify by the midpoint so an endpoint error cannot tilt the
    // whole constant part of a long ray.
    if(h0+h1<=0.f) return {dense,0.f};
    const float y0=clampf(h0/c.scale,0.f,cutoff),y1=clampf(h1/c.scale,0.f,cutoff);
    const float q=y1-y0;
    const float avg=fabsf(q)<.001f?1.f-q*(.5f-q*(1.f/6.f)):-expm1f(-q)/q;
    return {dense*expf(-y0)*avg,q};
}
SG float depth(Column c,float a,float b) {
    const float mid=seam(c,a,b);
    const float first=piece(c,a,mid).depth;
    return mid<b?first+piece(c,mid,b).depth:first;
}
SG float invert(Piece p,float target) {
    const float r=sat(target/p.depth);
    if(fabsf(p.q)<.001f) return r-.5f*p.q*r*(1.f-r);
    // For r close to 1 and appreciable extinction, form the complementary
    // part directly to avoid cancellation in 1 - r*(1-exp(-q)).
    if(r>.5f && p.q>1.f) return -logf((1.f-r)+r*expf(-p.q))/p.q;
    return -log1pf(r*expm1f(-p.q))/p.q;
}
SG float sample(Column c,float a,float b,float target) {
    const float mid=seam(c,a,b);
    Piece p=piece(c,a,mid);
    if(target<p.depth) return a+(mid-a)*sat(invert(p,target));
    if(mid>=b) return miss;
    target-=p.depth;
    p=piece(c,mid,b);
    return target<p.depth?mid+(b-mid)*sat(invert(p,target)):miss;
}
} // namespace heightFog
