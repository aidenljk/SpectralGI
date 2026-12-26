#pragma once
// A submerged receiver can see the sun after total internal reflection
// from a vertical face of water. Unfold the *receiver* across that face
// and refract through the waves at the new intersection. Merely changing
// the sign of the final direction samples the wrong patch of waves.
SG V mirrorAxis(V d,int mask) { return vec(mask&1?-d.x:d.x,d.y,mask&2?-d.z:d.z); }
SG float mirrorRadius(const SolarGuide& g) {
    return g.broad<.005f?.0028f:.009f+.024f*(1.f-g.flat.y);
}

namespace tankSun {
constexpr unsigned Corner=4; // both submerged faces, in addition to each individual mirror

#ifndef SPECTRALGI_PACKET
// The survey only allocates samples. A missing wall, a wet stair or
// a waterfall can fool it without changing a single optical boundary.
SG float boundary(const SurfaceGrid& grid,V p,V d,int axis,float reach) {
    const V a=axis==1?vec(1,0,0):vec(0,0,1);
    const float dir=dot3(d,a);
    if(fabsf(dir)<.006f) return 0.f;
    const float x=axis==1?p.x-grid.x:p.z-grid.z;
    // Vanilla insets a fluid face by a millimetre from the block edge.
    const float first=floorf(x)+(dir>0.f?.999f:.001f)-x;
    #pragma unroll 1
    for(int j=0;j<4;++j) {
        const float edge=first+copysignf(float(j),dir);
        const float t=edge/dir;
        if(t>reach+.1f) break;
        if(t<=0.f) continue;
        const V xWall=p+d*t;
        const int i=columnAt(grid,xWall+a*copysignf(.02f,dir));
        if(i<0) break;
        if(grid.columns[i].water<xWall.y-.05f) return edge;
    }
    return 0.f;
}

// A sun parallel to a side has no nominal intersection with it.
// A local wave slope can nevertheless bring a receiver within a few
// centimetres of that side into its reflected image.
SG float nearby(const SurfaceGrid& grid,V p,V flat,int axis,float reach,float radius) {
    const float d=axis==1?flat.x:flat.z;
    if(fabsf(d)*reach>radius) return 0.f;
    const float x=axis==1?p.x-grid.x:p.z-grid.z;
    const float part=x-floorf(x);
    const float edge=(part<.5f?.001f:.999f)-part;
    if(fabsf(edge)>radius || fabsf(edge+d*reach)>radius) return 0.f;
    const float step=edge+copysignf(.02f,edge);
    const int i=columnAt(grid,p+(axis==1?vec(step,0,0):vec(0,0,step)));
    return i>=0 && grid.columns[i].water<p.y-.05f?edge:0.f;
}

SG_OPTICAL void project(SolarGuide& g,V p,float h,float n,const KeyLight& k,float span) {
    if(!(h>.002f && h<80.f)) return;
    const auto& grid=params.waves.surface;
    const V flat=g.flat;
    const float reach=h/flat.y;
    float x=boundary(grid,p,mirrorAxis(flat,1),1,reach);
    float z=boundary(grid,p,mirrorAxis(flat,2),2,reach);
    const bool parallel=x==0.f && z==0.f;
    if(parallel) {
        if(params.camera[C_TIME]<0.f) return;
        const float radius=fminf(.24f,2.f*g.broad*reach);
        x=nearby(grid,p,flat,1,reach,radius);
        z=nearby(grid,p,flat,2,reach,radius);
        if(x==0.f && z==0.f) return;
        if(x!=0.f && z!=0.f) {
            if(fabsf(x)<fabsf(z)) z=0.f;
            else x=0.f;
        }
    }
    const int mask=(x!=0.f?1:0)|(z!=0.f?2:0);
    // Two orthogonal reflections commute. Keep broad images of both
    // single reflections even when predicting the double one.
    if(!parallel) g.mirrors|=mask|(mask==3?Corner:0);
    const V origin=p+vec(2.f*x,0.f,2.f*z);
    const Frame light=frameOf(k.dir);
    sunlight::Disk d{};
    const float weight=sunlight::project(d,origin,h,flat,k.dir,light.t,light.b,
        sqrtf(2.f*k.oneMinusCos),1.f/n,params.camera[C_TIME],params.waves,span,params.waterMesh);
    if(weight>0.f) {
        d.center=mirrorAxis(d.center,mask);
        d.u=mirrorAxis(d.u,mask);
        d.v=mirrorAxis(d.v,mask);
        if(parallel) {
            // The projected disk must overlap the side before reaching
            // the surface, or the ordinary proposal is preferable.
            const float edge=x+z;
            const float c=mask==1?d.center.x:d.center.z;
            const float r=mask==1?fabsf(d.u.x)+fabsf(d.v.x):fabsf(d.u.z)+fabsf(d.v.z);
            if((edge>0.f?c:-c)+1.5f*r<fabsf(edge)/h) return;
            g.mirrors|=mask;
        }
        if(mask!=3) d.inverse=-d.inverse;
        g.side=d;
        g.sideMass=fminf(mask==3?.65f:.87f,weight);
    }
}
#endif

SG float share(const SolarGuide& g) {
#ifndef SPECTRALGI_PACKET
    if(g.sideMass>0.f) return .36f;
#endif
    return .115f;
}
SG V sample(const SolarGuide& g,unsigned& seed) {
#ifndef SPECTRALGI_PACKET
    if(g.sideMass>0.f && random01(seed)<g.sideMass) return sunlight::sample(g.side,seed);
#endif
    int axis=g.mirrors;
    if((axis&3)==3) {
        const float u=random01(seed);
        axis=axis&Corner?(u<.375f?1:u<.75f?2:3):(u<.5f?1:2);
    }
    return sampleSolarLobe(mirrorAxis(g.flat,axis),mirrorRadius(g),seed);
}
SG float density(const SolarGuide& g,V wi) {
    const float r=mirrorRadius(g);
    const float x=(g.mirrors&1)?solarLobe(mirrorAxis(g.flat,1),wi,r):0.f;
    const float z=(g.mirrors&2)?solarLobe(mirrorAxis(g.flat,2),wi,r):0.f;
    float p=g.mirrors&Corner?.375f*(x+z)+.25f*solarLobe(mirrorAxis(g.flat,3),wi,r):
            g.mirrors==3?.5f*(x+z):x+z;
#ifndef SPECTRALGI_PACKET
    if(g.sideMass>0.f) p=(1.f-g.sideMass)*p+g.sideMass*sunlight::density(g.side,wi);
#endif
    return p;
}
} // namespace tankSun
