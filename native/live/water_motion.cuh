#pragma once
#include "../optics.cuh"

// One ray per render pixel on each side of the frame boundary. xyz is
// the unit direction just AFTER the first interface. abs(w) is distance to
// it, negative for reflection, zero outside water. All rows point up until
// the final write to NGX. Depth, opacity and radiance stay untouched.
namespace waterMotion {

struct Film {
    float c[14];
    float jx, jy;
};
struct Map {
    const F4* now;
    const F4* before;
    const PixelInfo* pixels;
    unsigned long long depth, motion;
    int w,h;
    Film cur,prev;
    int mode=1;
};

SG V incident(const Film& f,float x,float y,int w,int h) {
    const float u=(2.f*x/w-1.f)*f.c[12]*f.c[13], v=(2.f*y/h-1.f)*f.c[12];
    return unit(read3(f.c+3)+read3(f.c+6)*u+read3(f.c+9)*v);
}

// The current guide is either a point q in the previous eye frame or,
// at infinity, the direction n. Intersect the four neighbouring previous
// rays with the plane through q perpendicular to n. A zero of this 2-D
// field sees the current guide. In particular it is NOT enough to project
// the refracted world point with a pinhole camera.
struct Target { V q,n; float t; bool distant; };
SG bool residual(const Map& m,const Target& g,int x,int y,V& err) {
    const F4 r=m.before[y*m.w+x];
    const V u=color3(r);
    const float cosA=dot3(u,g.n);
    if(r.w*g.t<=0.f || fabsf(r.w-g.t)>.15f+.28f*fabsf(g.t) || cosA<.982f) return false;
    if(g.distant) {
        err=u/cosA-g.n;
    } else {
        const V w=g.q-incident(m.prev,x+m.prev.jx,y+m.prev.jy,m.w,m.h)*fabsf(r.w);
        const float s=dot3(w,g.n);
        if(s<0.f) return false;
        err=u*(s/cosA)-w;
    }
    return true;
}

// Invert the bilinear patch with a bounded Newton step. At an angular
// fold there may be several histories, or none. Reject an ill-conditioned
// patch, a discontinuity in the medium, a border or an unresolved step.
SG bool step(const Map& m,const Target& g,float x,float y,float& dx,float& dy) {
    x-=m.prev.jx; y-=m.prev.jy;
    if(!(x>=0.f && x<m.w-1 && y>=0.f && y<m.h-1)) return false;
    const int ix=int(x), iy=int(y);
    const float u=x-ix, v=y-iy;
    V a,b,c,d;
    if(!residual(m,g,ix,iy,a) || !residual(m,g,ix+1,iy,b) ||
       !residual(m,g,ix,iy+1,c) || !residual(m,g,ix+1,iy+1,d)) return false;
    const V lo=mix3(a,b,u), hi=mix3(c,d,u);
    const V e=mix3(lo,hi,v), ex=mix3(b-a,d-c,v), ey=hi-lo;
    const float J=dot3(cross3(ex,ey),g.n);
    const float norm=dot3(ex,ex)+dot3(ey,ey);
    if(!(fabsf(J)>.055f*norm)) return false;
    dx=dot3(cross3(ey,e),g.n)/J;
    dy=dot3(cross3(e,ex),g.n)/J;
    return true;
}

// Second differences in the optical ray map isolate curvature. A broad
// wave can remain locally affine even when a grazing pixel covers many
// centimetres. Check both frames, as a wave can move through its point
// of inflection. Preserve the virtual-depth velocity across interfaces.
SG float bending(const F4* rays,int x,int y,int w,int h,float t) {
    if(x<1 || y<1 || x>=w-1 || y>=h-1) return 1.e5f;
    const F4* s=rays+(y*w+x);
    const F4 c=s[0],l=s[-1],r=s[1],u=s[-w],d=s[w];
    if(!(c.w*t>0 && l.w*t>0 && r.w*t>0 && u.w*t>0 && d.w*t>0)) return 1.e5f;
    const V centre=color3(c)*2.f;
    const V a=color3(l)+color3(r)-centre,b=color3(u)+color3(d)-centre;
    return dot3(a,a)+dot3(b,b);
}
SG float curvature(const Map& m,int x,int y,float px,float py,float t) {
    if(!(px>=0 && px<m.w && py>=0 && py<m.h)) return 1.e5f;
    const int ix=int(px-m.prev.jx+.5f),iy=int(py-m.prev.jy+.5f);
    const float change=fmaxf(bending(m.now,x,y,m.w,m.h,t),bending(m.before,ix,iy,m.w,m.h,t));
    return sqrtf(change)*m.h/(2.f*m.cur.c[12]);
}

// (px,py) enters as the conventional virtual-depth reprojection, which
// remains the fallback in disocclusions and at singularities. The output
// is in unjittered previous-image coordinates including the centre .5.
SG bool match(const Map& m,int x,int y,float depth,float& px,float& py) {
    const int i=y*m.w+x;
    const F4 r=m.now[i];
    if(r.w==0.f) return false;
    const V n=color3(r), v=incident(m.cur,x+m.cur.jx,y+m.cur.jy,m.w,m.h);
    const float first=fabsf(r.w);
    // Project a render pixel onto the tangent plane. At grazing
    // incidence it can span several short crests, so inverting one
    // jittered ray would alias the motion of the unresolved image.
    const float width=2.f*m.cur.c[12]*first/(m.h*fmaxf(.01f,fabsf(v.y)));
    const float resolved=1.f-smooth01((width-.036f)*41.6667f);
    float trust=resolved;
    if(m.mode>1 && resolved<1.f) {
        // Screen-space angular curvature in pixels. A pure size
        // cutoff cannot distinguish a long swell from capillaries.
        const float change=curvature(m,x,y,px,py,r.w);
        trust=fmaxf(trust,1.f-smooth01((change-.4f)/1.6f));
    }
    if(trust<=0.f) return false;
    const float d=(depth/dot3(v,read3(m.cur.c+3))-first)/m.pixels[i].virtualScale;
    // A missing second hit into water is dominated by in-scattering.
    // A ray escaping to air can instead use its direction at infinity.
    const bool distant=d<.001f;
    if(distant && n.y<=0.f) return false;
    const V q=(read3(m.cur.c)-read3(m.prev.c))+v*first+n*d;
    const Target g{q,n,r.w,distant};
    const float limit=clampf(.0125f*m.h,3.f,10.f);
    float a,b,c,e;
    if(!step(m,g,px,py,a,b) || a*a+b*b>limit*limit ||
       !step(m,g,px+a,py+b,c,e) || !(c*c+e*e<.49f)) return false;
    if(trust>resolved) {
        // Aliased short waves can appear deceptively flat. Bound only
        // the additional correction to the virtual-depth prediction.
        const float d2=(a+c)*(a+c)+(b+e)*(b+e);
        const float speed=m.mode==2?.5f:m.mode==3?1.f:1.5f;
        trust=resolved+(trust-resolved)*(1.f-smooth01((d2/(speed*speed)-.5f)/1.5f));
        if(trust<=0.f) return false;
    }
    px+=trust*(a+c);
    py+=trust*(b+e);
    return true;
}

#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
extern "C" __global__ void waterReproject(Map m) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=m.w || y>=m.h || m.now[y*m.w+x].w==0.f) return;
    const int top=m.h-1-y;
    const float depth=surf2Dread<float>(m.depth,x*4,top);
    const float2 mv=surf2Dread<float2>(m.motion,x*8,top);
    const float cx=x+m.cur.jx, cy=y+m.cur.jy;
    float px=cx+mv.x, py=cy-mv.y;
    if(match(m,x,y,depth,px,py))
        surf2Dwrite(make_float2(px-cx,cy-py),m.motion,x*8,top);
}
#endif

} // namespace waterMotion
