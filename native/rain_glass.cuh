#pragma once
#include "rough_boundary.cuh"

// Rain intercepted by vertical glass. Two independent populations of
// pinned caps and a much sparser set of gravity-driven rivulets. All
// quantities are in metres and seconds. Evaluate the field at the hit
// for both light and camera paths, including a random seek in a movie.
namespace rainGlass {
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_GLASS static __device__ __noinline__
#else
#define SG_GLASS SG
#endif

struct Patch {
    float u,y;
    unsigned origin,key;
};

struct Relief {
    float h,du,dy;

    // h = peak * (1-r^2)^2 on the unit disk. The value and slope both
    // vanish at the rim. A curved centre line uses u - centre(y).
    __host__ __device__ void add(float u,float y,float r,float stretch,float peak,float tilt=0.f) {
        const float v=y/stretch;
        const float d=u*u+v*v;
        if(!(d<r*r)) return;
        const float q=1.f-d/(r*r),m=-4.f*peak*q/(r*r);
        h+=peak*q*q;
        du+=m*u;
        dy+=m*(v/stretch-u*tilt);
    }
};

SG unsigned site(unsigned x,unsigned y,unsigned key) {
    return hash32(x*0x9e3779b9u ^ y*0x85ebca6bu ^ key);
}

template<int N>
SG void pinned(Relief& out,Patch p,float clock,float load) {
    // Each jittered centre can land anywhere in its cell. Support is
    // strictly below half a cell, so the nearest four cells suffice.
    const float x=N*p.u,y=N*p.y;
    const int i=int(floorf(x-.5f)),j=int(floorf(y-.5f));
    #pragma unroll 1
    for(int k=0;k<4;++k) {
        const int a=i+(k&1),b=j+(k>>1);
        unsigned seed=site(p.origin*N+unsigned(a),unsigned(b),p.key^unsigned(N)*0x632be59bu);
        const float u=(x-a)-random01(seed);
        const float v=(y-b)-random01(seed);
        if(u*u+v*v>.16f) continue;
        const float size=random01(seed);
        // Asynchronous growth and release. The shorter cycles represent
        // small beads disappearing into a larger drop. Never reseed on a
        // camera cut, a weather interpolation, or a block boundary.
        const float rate=float(1u+(randomWord(seed)&3u))/32.f;
        const float t=wrapSample(clock*rate+random01(seed));
        const float age=smooth01(t*12.f)*smooth01((1.f-t)*9.f)*(.8f+.2f*t);
        const float r=(.087f+.246f*size*size)*load*age;
        constexpr float unitLength=1.f/N;
        out.add(u*unitLength,v*unitLength,r*unitLength,1.f+.15f*size,
                (r*unitLength)*(.28f+.12f*size));
    }
}

SG void rivulet(Relief& out,Patch p,float clock,float load) {
    constexpr int N=16;
    const float x=N*p.u;
    const int i=int(floorf(x));
    unsigned seed=site(p.origin*N+unsigned(i),0x5bd1e995u,p.key);
    const float delta=(x-i-(.26f+.48f*random01(seed)))*(1.f/N);
    if(fabsf(delta)>.015f) return;
    // One 2 m period per lane. The front descends at 9 to 31 cm/s.
    // Pinching the tail and varying the path breaks up straight lines.
    const float rate=float(3u+(randomWord(seed)&7u))/64.f;
    const float advance=wrapSample(clock*rate+random01(seed));
    const float y=p.y+2.f*advance;
    const float v=y-2.f*floorf((y+.125f)*.5f);
    const float reach=.14f+.31f*random01(seed);
    if(v<-.03f || v>reach) return;
    float s,c,t,b;
    sincosf(31.f*p.y+2.f*PI*random01(seed),&s,&c);
    sincosf(87.f*p.y+2.f*PI*random01(seed),&t,&b);
    const float u=delta-(.0031f*s+.0011f*t);
    const float tilt=(.0031f*31.f)*c+(.0011f*87.f)*b;
    const float r=(.004f+.0058f*random01(seed))*load;
    out.add(u,v,r,1.75f,r*.40f,tilt);
    if(!(v>0.f && v<reach)) return;
    const float a=sat(v/.012f),d=1.f-v/reach;
    const float fade=smooth01(a)*smooth01(d);
    const float k=.22f+.09f*t,w=r*k*fade;
    if(!(w>1.e-9f && fabsf(u)<w)) return;
    const float slope=r*(.09f*87.f*b*fade+k*(6.f*a*(1.f-a)*smooth01(d)/.012f-
                                            smooth01(a)*6.f*d*(1.f-d)/reach));
    // The centre line, height and width all vary along the trail.
    const float q=1.f-u*u/(w*w);
    out.add(u,0.f,w,1.f,w*.24f,tilt);
    out.dy+=.24f*q*(4.f-3.f*q)*slope;
}

// Exterior access is evaluated one column out. For a centre pane,
// stepping only a few millimetres tests the roof of the pane itself.
SG_GLASS bool relief(V& ns,V p,V ng,const WaveField& f,float moisture,float speed,float wind) {
    const bool xFace=fabsf(ng.x)>.99999f;
    if(!xFace && !(fabsf(ng.z)>.99999f)) return false;
    const V outside=p+ng*.5625f;
    const int at=columnAt(f.surface,outside);
    if(at>=0) {
        const auto cell=f.surface.columns[at];
        if(cell.roof>p.y+.075f || cell.water>=p.y) return false;
    }
    if(f.climate) moisture*=f.climate->weight(climate::Rain,outside.x,p.y,outside.z);
    const float incidence=-(ng.x*cosf(wind)+ng.z*sinf(wind))*clampf(speed,0.f,28.f);
    const float splash=.13f+.87f*sat((incidence+1.f)*.16f);
    const float load=sqrtf(sat(moisture*splash*(1.42f*f.rain/(1.25f+f.rain))));
    if(!(load>0.f)) return false;
    const float x=p.x+f.driftX,z=p.z+f.driftZ;
    const unsigned plane=16u*unsigned(xFace?f.cellX:f.cellZ)+unsigned(int(floorf(16.f*(xFace?x:z)+.5f)));
    const Patch patch{xFace?z:x,p.y,unsigned(xFace?f.cellZ:f.cellX),
        site(plane,xFace?1u:2u,ng.x+ng.z>0.f?0x243f6a88u:0x9e3779b9u)};
    // Keep submillimetre motion at the end of the weather cycle.
    const float clock=f.clock-64.f*floorf(f.clock*(1.f/64.f));
    Relief r{};
    pinned<96>(r,patch,clock,load);
    pinned<32>(r,patch,clock,load);
    rivulet(r,patch,clock,load);
    if(!(r.h>0.f)) return false;
    const V u=xFace?vec(0,0,1):vec(1,0,0);
    // Blend overlapping caps without an unbounded contact angle.
    // Preserve gradients up to 0.4, then approach slope 0.625 smoothly.
    const float slope=sqrtf(r.du*r.du+r.dy*r.dy);
    const float d=fmaxf(0.f,slope-.4f);
    const float k=d>0.f?(.4f+.225f*d/(.225f+d))/slope:1.f;
    ns=unit(ng-(u*r.du+vec(0,r.dy,0))*k);
    return true;
}

// On each chord of the projected disk, let theta run from -pi/2 to pi/2.
// Translate by the facet angle in an unbounded coordinate F(theta).
// Keep Snell and Fresnel exact inside the central cone. A tangent tail
// matches both angle and derivative there. At the rim the projected
// Jacobian tends to one on BOTH sides. Unequal rim derivatives can trap
// paths exponentially fast on repeated reflections in a collapsed wedge.
struct Section {
    V axis;
    float angle;
    __host__ __device__ V map(V w,V from,V to,bool inverse,float& H) const {
        constexpr float core=.5585993153f,tanCore=.625f,cos2=64.f/89.f;
        H=1.f;
        if(!(angle>0.f)) return w;
        const V a=cross3(axis,from),dest=cross3(axis,to);
        const float sign=dot3(w,from)<0.f?-1.f:1.f;
        const float x=sign*dot3(w,a),z=sign*dot3(w,from),r2=x*x+z*z;
        if(!(r2>1.e-20f)) return w;
        const bool inside=fabsf(x)<=z*tanCore;
        const float y=sign*dot3(w,to);
        if(inside && fabsf(dot3(w,dest))<=y*tanCore) {
            H=y/z;
            return w;
        }
        // F is theta in the core and affine in tan(theta) outside.
        // Between two tails on the same side, cancel the denominator
        // analytically. Even the tangent ray has a well-defined limit.
        const float delta=inverse?angle:-angle;
        const float shifted=x+(delta/cos2)*z;
        float X,Z;
        if(!inside && x*shifted>0.f && fabsf(shifted)>z*tanCore) {
            const float scale=sqrtf(r2/(shifted*shifted+z*z));
            X=shifted*scale; Z=z*scale;
            H=scale*scale*scale;
        } else if(inside) {
            const float target=atan2f(x,z)+delta;
            const float q=copysignf(tanCore+(fabsf(target)-core)/cos2,target);
            Z=sqrtf(r2/(1.f+q*q)); X=Z*q;
            H=(Z/z)*(Z*Z/(cos2*r2));
        } else {
            const float target=copysignf(core+cos2*(fabsf(x)/z-tanCore),x)+delta;
            float sa,ca;
            sincosf(target,&sa,&ca);
            const float r=sqrtf(r2);
            X=r*sa; Z=r*ca;
            H=(Z/z)*(cos2*r2/(z*z));
        }
        return axis*dot3(w,axis)+(dest*X+to*Z)*sign;
    }
};
SG Section section(V g,V n) {
    const V axis=cross3(g,n);
    const float s=sqrtf(dot3(axis,axis));
    return s>1.e-7f?Section{axis*(1.f/s),atan2f(s,dot3(g,n))}:Section{};
}

// Collapse the millimetre separation, retaining TWO optical boundaries.
// Air sees the curved cap first. Glass sees a planar interface first.
// The medium stack only changes on a net crossing of the glass face.
// Reflections inside the water alternate between the two boundaries.
SG_GLASS rough::Exit sample(V dir,V ng,V ns,float ni,float nt,float nw,bool light,unsigned seed,float trial=-1.f) {
    const bool entering=dot3(dir,ng)<0.f;
    const Section frame=section(ng,ns);
    bool cap=entering;
    float weight=1.f;
    int hits=0;
    #pragma unroll 1
    for(;;) {
        const bool first=hits==0;
        const bool target=cap!=entering;
        const float from=first?ni:nw,to=first?nw:(target?nt:ni);
        const V face=first==cap?ng:-ng;
        const V tilted=first?ns:-ns;
        float incident,exit;
        const V w=cap?frame.map(dir,ng,ns,false,incident):dir;
        const Interface f=solveInterface(w,cap?tilted:face,from,to);
        const float draw=random01(seed);
        const bool reflect=(first && trial>=0.f?trial:draw)<f.fresnel;
        V out=reflect?f.reflected:f.refracted;
        if(cap) {
            out=frame.map(out,ns,ng,true,exit);
            if(light) weight*=incident*exit;
        }
        out=unit(out);
        ++hits;
        if(first==reflect) {
            const float eta=target?ni/nt:1.f;
            return {out,weight,eta*eta,target,hits};
        }
        // Nearly tangent internal rays can stay trapped. Compensated
        // survival gives an unbounded tail, shared by reverse walks.
        if(hits>=12) {
            const float q=float(hits)/float(hits+3);
            if(random01(seed)>=q) return {gray(0.f),0.f,1.f,false,hits};
            weight/=q;
        }
        dir=out;
        cap=!cap;
    }
}
#undef SG_GLASS
} // namespace rainGlass
