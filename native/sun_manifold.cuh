#pragma once
// Directional-light manifold on a horizontal water triangle. The wave is
// an optical normal field, as it is in the ordinary path tracer. Both
// directions of MIS select *one* solution from the flat initial guess.
namespace waterSun {
struct Path {
    V origin;              // same offset as the actual continuation
    float level,wx,wz;     // plane and the upward direction on the water side
    float score;           // continuation density relative to the source density
};
struct Root {
    V wi;
    float distance,transmission,jacobian;
};

SG bool horizontal(V normal) {
    return fabsf(normal.y)>.99999f && fabsf(normal.x)<1.e-6f && fabsf(normal.z)<1.e-6f;
}
SG bool sameLevel(float level,float y) {
    // A few float ulps for the two triangle intersections. A relative
    // geometry tolerance of .002 merged distinct steps at build height.
    return fabsf(level-y)<=3.e-5f+4.e-7f*fabsf(level);
}

// D(X) is the offset from the water vertex X to the horizontal receiver
// plane. Solve X + D(X) = P in *receiver-relative* coordinates. Unlike an
// angular residual, this has the identity derivative for flat water even
// when the receiver is a millimetre below the surface.
struct Map {
    V wi;
    float dx,dz,a,b,c,d,det,cosRatio,transmission;
};
SG bool landing(V light,V normal,V mx,V mz,float n,float height,Map& r) {
    const float ci=dot3(normal,light);
    if(!(ci>1.e-3f)) return false;
    const Interface f=solveInterface(-light,normal,1.f,n);
    const V v=-f.refracted;
    const float ct=dot3(v,normal);
    if(!(v.y>1.e-4f && ct>1.e-3f && f.fresnel<1.f)) return false;
    const float eta=1.f/n,g=ct-eta*ci,gp=eta*(eta*ci/ct-1.f);
    const V vx=mx*g+normal*(gp*dot3(mx,light));
    const V vz=mz*g+normal*(gp*dot3(mz,light));
    const float sx=v.x/v.y,sz=v.z/v.y,t=height/v.y;
    r.wi=v;
    r.dx=sx*height;
    r.dz=sz*height;
    r.a=1.f-t*(vx.x-sx*vx.y);
    r.b=    -t*(vz.x-sx*vz.y);
    r.c=    -t*(vx.z-sz*vx.y);
    r.d=1.f-t*(vz.z-sz*vz.y);
    r.det=r.a*r.d-r.b*r.c;
    r.cosRatio=ci/ct;
    r.transmission=1.f-f.fresnel;
    return true;
}

// Refraction at a fixed optical normal gives dOmega_water/dOmega_air =
// cos_i / (n^2 cos_t). Motion of the intersection multiplies its inverse
// by |det(I + D')|. The receiver's cosine already lives in BSDF.value.
// No projection onto a nearly grazing receiver, area clamp or finite difference.
SG float density(const Map& r,float n) { return fabsf(r.det)*n*n/r.cosRatio; }

SG_OPTICAL bool solve(V p,V light,float level,float n,float time,const WaveField& field,Root& root) {
    const float h=level-p.y;
    if(!(h>0.f)) return false;
    const V up=vec(0.f,1.f,0.f);
    const V flat=-solveInterface(-light,up,1.f,n).refracted;
    if(!(flat.y>1.e-4f)) return false;
    float x=flat.x*h/flat.y,z=flat.z*h/flat.y;
    // When a fold or a visibility boundary defeats this deterministic
    // solve, the ordinary path has unit weight. No random retry loop.
    for(int i=0;i<12;i++) {
        V mx,mz;
        const V normal=waterNormalD(up,vec(p.x+x,level,p.z+z),time,field,mx,mz);
        Map r;
        if(!landing(light,normal,mx,mz,n,h,r)) return false;
        const float rx=x-r.dx,rz=z-r.dz;
        if(rx*rx+rz*rz<=4.e-12f*h*h) {
            // This density differentiates ordinary Snell refraction.
            // Leave both warped strips to the continuation estimator,
            // with weight one on replay (mneeContinuation).
            if(normal.y<waveFrame::MIN_COS || !waveFrame::ordinary(light,up,normal) ||
               !waveFrame::ordinary(r.wi,up,normal)) return false;
            root={r.wi,h/r.wi.y,r.transmission,density(r,n)};
            return root.jacobian>0.f;
        }
        if(!(fabsf(r.det)>1.e-8f)) return false;
        const float dx=(r.d*rx-r.b*rz)/r.det,dz=(r.a*rz-r.c*rx)/r.det;
        // Limit an ill-conditioned step without modifying the final pdf.
        const float len2=dx*dx+dz*dz,limit=.25f+.1f*h;
        const float scale=len2>limit*limit?limit*rsqrtf(len2):1.f;
        x-=dx*scale; z-=dz*scale;
    }
    return false;
}

// Power heuristic with common factors divided out. Return both weights
// without cancellation when either proposal is several orders weaker.
SG float weight(float jacobian,float score,bool source) {
    const float scale=fmaxf(jacobian,score);
    if(!(scale>0.f)) return source?0.f:1.f;
    const float a=jacobian/scale,b=score/scale;
    return (source?a*a:b*b)/(a*a+b*b);
}
SG bool sameRoot(const Root& r,float x,float z) {
    const float dx=r.wi.x-x,dz=r.wi.z-z;
    return dx*dx+dz*dz<=1.e-10f;
}
}
