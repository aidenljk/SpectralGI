#pragma once
// Proposal for a finite sun seen through a wave field. All coordinates below
// are slopes (x/y,z/y). Use +Y toward the air and a signed plane height.
// The real shadowing, Fresnel factors, multiple roots and the shape of the
// source are all decided by the path walk. No root owns any light.
namespace sunlight {
// On a stepped shoreline the column above the receiver need not be
// the column through which the light exits. Follow two fixed-point
// steps along the flat prediction. Keep the original plane if a step
// leaves the survey, reaches an unrelated level or cycles. This is
// only a proposal. Visibility and the true intersection stay traced.
SG float projectedDepth(const SurfaceGrid& grid,V p,V d,float initial) {
    if(grid.levels!=SurfaceGrid::Mixed || !(initial>.002f && initial<80.f && d.y>.1f)) return initial;
    const V slope=d/d.y;
    float h=initial;
    for(int j=0;j<2;j++) {
        const int i=columnAt(grid,p+slope*h);
        if(i<0) return initial;
        const float next=grid.columns[i].water-p.y;
        if(!(next>.002f && next<80.f) || fabsf(next-initial)>2.f) return initial;
        if(fabsf(next-h)<.01f) return next;
        h=next;
    }
    return initial;
}

struct Disk {
    V center, u, v;         // center.y=1 and tangent columns have y=0
    float inverse;          // reciprocal of the signed 2x2 determinant
};
// In squared radius q the core has density 1 on [0,1-e], plus
// (e/(q-1+2e))^2 outside, of mass e. The continuous tail covers a
// non-elliptical rim and prevents a rounded boundary sample losing its pdf.
constexpr float edge=.08f;
SG V sample(const Disk& d,unsigned& seed) {
    const float u=random01(seed);
    const float q=u<=1.f-edge?u:1.f-2.f*edge+(edge*edge)/(1.f-u);
    const float r=sqrtf(q), phi=2.f*PI*random01(seed);
    float s,c;
    sincosf(phi,&s,&c);
    return unit(d.center+d.u*(c*r)+d.v*(s*r));
}
SG float density(const Disk& d,V wi) {
    if(!(wi.y>0.f)) return 0.f;
    const V a=wi-d.center*wi.y;
    const float x=(a.x*d.v.z-a.z*d.v.x)*d.inverse;
    const float z=(a.z*d.u.x-a.x*d.u.z)*d.inverse;
    // d(omega) = cos^3(theta) d(slope_x) d(slope_z). Cancel three
    // factors of cos(theta) in the tail to avoid infinities at grazing angles.
    const float r2=x*x+z*z, c2=wi.y*wi.y, scale=fabsf(d.inverse)/PI;
    if(r2<=(1.f-edge)*c2) return scale/(c2*wi.y);
    const float tail=edge/(r2-(1.f-2.f*edge)*c2);
    return scale*tail*tail*wi.y;
}

struct Jacobian {
    V dx,dz;
};
SG V solve(const Jacobian& j,V r,float inverse) {
    return vec((j.dz.z*r.x-j.dz.x*r.z)*inverse,0.f,(j.dx.x*r.z-j.dx.z*r.x)*inverse);
}

// Upward direction a = eta L + gamma n, gamma = Ct - eta Ci.
// Differentiate the *negative* of air -> liquid refraction, then a/a.y.
SG V slopeDerivative(V a,V da) {
    return (da-a*(da.y/a.y))/a.y;
}

// Elevation and both one-sided derivatives of the actual triangle.
// Use its 0--2 diagonal and the same local anchor as the intersection
// structure. Missing cells and unrelated storeys leave the mean plane.
struct Surface { float y,x,z; };
SG Surface surface(const WaterMeshBuild& b,V p,float plane) {
    const float u=(p.x-b.offsetX)+WATER_LOOKUP/2, v=(p.z-b.offsetZ)+WATER_LOOKUP/2;
    if(!(u>=0.f && u<WATER_LOOKUP && v>=0.f && v<WATER_LOOKUP)) return {plane,0.f,0.f};
    const WaterTop c=b.top[int(v)*WATER_LOOKUP+int(u)];
    if(!c.tile || c.tile>b.fine || fabsf(c.level-plane)>.125f) return {plane,0.f,0.f};
    const float x=(u-int(u))*b.rate, z=(v-int(v))*b.rate;
    const Quad& q=b.faces[((c.tile-1)*b.rate+unsigned(z))*b.rate+unsigned(x)];
    const float dx=x-int(x), dz=z-int(z);
    const float a=q.v[0].y;
    const float hx=dx<=dz?q.v[2].y-q.v[1].y:q.v[3].y-a;
    const float hz=dx<=dz?q.v[1].y-a:q.v[2].y-q.v[3].y;
    return {a+hx*dx+hz*dz,hx*b.rate,hz*b.rate};
}

// Set eta to mirrorEta for reflection. Then vector a points
// from the reflecting surface back to the observer at p. Use a negative h (the
// observer is above the surface), so X=p+h*a/a.y still lies on the
// wave. The direction drawn at p is the negative of the sampled vector.
constexpr float mirrorEta=-1.f;

// Implicit differential. At the intersection X=p+h*s, solve s = S(X,L)
// where S is the transmitted or reflected direction in slope space.
// On a plane dX/ds = h I. On the mesh h=H(X)-p.y, so
// dX/ds = h (I + s grad(H)^T / (1 - grad(H).s)), in horizontal coordinates.
// In both cases ds = (I - (dS/dX)(dX/ds))^-1 (dS/dL) dL.
// A singular or poorly predicted caustic falls back to the wide proposal.
SG float project(Disk& d,V p,float h,V flat,V light,V axisU,V axisV,float radius,
                 float eta,float time,const WaveField& waves,float spread=0.f,const WaterMeshBuild& mesh={}) {
    const bool mirror=eta==mirrorEta;
    V s=flat/flat.y;
    const float plane=p.y+h;
    V hit=p+s*h;
    for(int it=0;it<(mirror?5:3);++it) {
        V slope{};
        if(mesh.top) {
            const Surface t=surface(mesh,hit,plane);
            hit.y=t.y;
            h=t.y-p.y;
            if(!((mirror?-h:h)>.002f)) return 0.f;
            s=(hit-p)/h;
            const float cosG=1.f-t.x*s.x-t.z*s.z;
            if(!(cosG>.075f)) return 0.f;
            slope=vec(t.x,0.f,t.z)/cosG;
        }
        V nx,nz;
        const V n=waterNormalD(vec(0.f,1.f,0.f),hit,time,waves,nx,nz);
        const float ci=dot3(n,light);
        if(ci<.015f) return 0.f;
        const float ct=mirror?ci:sqrtf(1.f-eta*eta*(1.f-ci*ci)), g=ct-eta*ci;
        const float dg=eta*eta*ci/ct-eta;
        const V a=light*eta+n*g;
        if(!(a.y>.15f)) return 0.f;
        const V error=a/a.y-s;
        const V sx=slopeDerivative(a,nx*g+n*(dg*dot3(nx,light)));
        const V sz=slopeDerivative(a,nz*g+n*(dg*dot3(nz,light)));
        const V along=sx*s.x+sz*s.z;
        const Jacobian j{vec(1.f,0.f,0.f)-(sx+along*slope.x)*h,
                         vec(0.f,0.f,1.f)-(sz+along*slope.z)*h};
        const float det=j.dx.x*j.dz.z-j.dx.z*j.dz.x;
        if(!(fabsf(det)>1.e-4f)) return 0.f;
        const float inverse=1.f/det;
        V step=solve(j,error,inverse);
        const float move=dot3(step,step);
        if(!(move<(mirror?4.f:.1f))) return 0.f;
        if(it<(mirror?4:2) && move>1.e-9f) {
            if(mirror && move>0.11560f) step=step*(0.340f*rsqrtf(move));
            if(mesh.top) hit=hit+(step+s*dot3(slope,step))*h;
            else { s=s+step; hit=p+s*h; }
            continue;
        }
        const float residual=sqrtf(dot3(error,error))*a.y;
        if(!(residual<.008f)) return 0.f;
        const float width=radius*(1.06f+fminf(.8f,residual*190.f));
        const V du=slopeDerivative(a,axisU*eta+n*(dg*dot3(n,axisU)));
        const V dv=slopeDerivative(a,axisV*eta+n*(dg*dot3(n,axisV)));
        V u=solve(j,du,inverse)*width, v=solve(j,dv,inverse)*width;
        float area=u.x*v.z-u.z*v.x;
        if(spread>0.f && fabsf(area)>1.e-8f) {
            // All wavelengths travel together up to the surface. The hero's
            // narrow disk can miss the other three entirely. Differentiate
            // the same root in eta, then stretch along that direction in
            // unit-disk coordinates. Keep the orthogonal angular resolution.
            const V da=light-n*(ci+eta*(1.f-ci*ci)/ct);
            const V delta=solve(j,slopeDerivative(a,da),inverse)*spread;
            const V stretch=unit(solve({u,v},delta,1.f/area));
            u=u+delta*stretch.x;
            v=v+delta*stretch.z;
            area=u.x*v.z-u.z*v.x;
        }
        if(!(fabsf(area)>1.e-8f && dot3(u,u)+dot3(v,v)<.02f)) return 0.f;
        d={s+step,u,v,1.f/area};
        const float nonlinear=sat(3.f*(sqrtf(dot3(sx,sx))+sqrtf(dot3(sz,sz)))*fabsf(h));
        return (.92f-.27f*nonlinear)/(1.f+residual*200.f);
    }
    return 0.f;
}
} // namespace sunlight
