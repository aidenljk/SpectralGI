#pragma once
// Project the *sampled* ray to the base plane. This gives the same transmittance
// from anywhere along the ray below the cloud (including an MIS connection).
// In-cloud vertices interpolate the remaining optical thickness up to the cloud top.
namespace cloud {
// At grazing incidence the column is elongated on the ground. More
// samples along the ray suppress bands across a resolved Moon. Keep
// the live sample budget constant and retain a finer film grid.
// Unprofiled captures use the original quadrature.
struct Budget { int side,steps; };
SG Budget budget(bool photo,const LunarDisc& moon,float sunHeight) {
    const bool grazing=moon.values && moon.phase!=4 && moon.axis.w>0.f &&
                       sunHeight<=0.f && sunHeight>=-.25f;
    if(photo) return {1024,grazing?32:8};
    return grazing?Budget{256,12}:Budget{512,3};
}
SG float lookup(const CloudShadow& s,int layer,int x,int y,float u,float v) {
    if (layer>=s.layers) return 1.f;
    const int m=s.width-1; // power-of-two repeating tile
    const int x0=x&m,x1=(x+1)&m,y0=(y&m)*s.width,y1=((y+1)&m)*s.width;
    const float* p=s.samples+layer*s.width*s.width;
    const float a=p[y0+x0]*(1.f-u)+p[y0+x1]*u,b=p[y1+x0]*(1.f-u)+p[y1+x1]*u;
    return a*(1.f-v)+b*v;
}
// Horizontal coordinates are periodic. The receiver can be in world
// space or relative to the eye, provided its base and offsets use the
// same frame. Successive shadow planes share one projected coordinate.
struct Column {
    int x,y,lo;
    float u,v,height;
};
SG Column project(const CloudShadow& s,V p,V d,float base,float ox,float oz) {
    const float t=(base-p.y)/fmaxf(.001f,d.y);
    const float x=(ox+(p.x+d.x*t)*s.scale)*s.width-.5f;
    const float y=(oz+(p.z+d.z*t)*s.scale)*s.width-.5f;
    const int ix=int(floorf(x)),iy=int(floorf(y));
    const float h=sat((p.y-base)*s.invHeight)*s.layers;
    const int lo=min(s.layers-1,int(h));
    return {ix,iy,lo,x-ix,y-iy,h-lo};
}
SG float value(const CloudShadow& s,const Column& c,int offset) {
    return lookup(s,c.lo+offset,c.x,c.y,c.u,c.v);
}
// Interpolate optical thickness along the beam. Let U and L be the
// average extinction above and below this point within the current
// slice of length d. Its remaining optical depth is exactly
// (1-h) [delta + h d (U-L)] for a full-slice thickness delta.
// Numerical U-L and the filtered tile can disagree. Clamp to the
// neighbouring planes so no extrapolation can create light.
SG float remaining(float top,float bottom,float h,float difference) {
    const float delta=fmaxf(0.f,bottom-top);
    return top+clampf((1.f-h)*(delta+h*difference),0.f,delta);
}
SG float opticalDepth(float transmission) {
    return -logf(fmaxf(1.e-16f,transmission));
}
SG_OPTICAL float transmission(const CloudShadow& s,V p,V d) {
    if ((p.y-s.base)*s.invHeight>=1.f || d.y<=0.f) return 1.f;
    const Column c=project(s,p,d,s.base,s.offsetX,s.offsetZ);
    const float a=value(s,c,0);
    if (c.height==0.f) return a;
    const float b=value(s,c,1);
    return expf(-remaining(opticalDepth(b),opticalDepth(a),c.height,0.f));
}
} // namespace cloud
