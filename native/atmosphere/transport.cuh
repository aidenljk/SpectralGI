#pragma once
#include "ordinates.cuh"

namespace atmosphere {
struct Shadow { float begin,end; };
// The collimated sunlight is occluded inside the half-cylinder behind
// the planet. A midpoint test alone makes the terminator jump a whole
// quadrature interval whenever the sun moves.
SG Shadow earthShadow(float r,float h,float s,float v,float dot,float end) {
    if (s>=0.f && r*s+end*dot>=0.f) return {};
    const float a=fmaxf(1.e-16f,1.f-dot*dot);
    const float b=r*(v-s*dot),c=h*(2.f*PLANET+h)-sq(r*s);
    const float disc=b*b-a*c;
    if (disc<=0.f) return {};
    const float d=sqrtf(disc);
    const float g=b>0.f?-b-d:-b+d;
    const float x=g/a,y=c/g;
    const float lo=fmaxf(0.f,fminf(x,y)),hi=fminf(end,fmaxf(x,y));
    if (hi<=lo || r*s+.5f*(lo+hi)*dot>=0.f) return {};
    return {lo,hi};
}
SG F4 beamThrough(const Gas& gas,V column) {
    const V t=transmittance(opticalDepth(gas,column));
    return four(t,t.y*column.z);
}
// Mean scattering position in a homogeneous cell. For small optical
// depths the 1/tau terms in the closed form nearly cancel.
SG float collisionMean(float tau,float t) {
    return tau<.08f?.5f-tau*(1.f/12.f-tau*tau*(1.f/720.f)):1.f/tau-t/(1.f-t);
}
SG F4 beamAt(const Grid& g,const Gas& gas,float h,float v,float projection,float dot,float t) {
    const float z=clampf(altitude(h,v,t),0.f,TOP);
    const float u=(projection+t*dot)/(PLANET+z);
    return beamThrough(gas,solarColumns(g.columns,z,u));
}

// The observer looks from a radius R+h along cosine v. The sun is at
// cosine s and dot is invariant along the entire unbent path to space.
// Integrate first and higher orders separately so the direct source only
// has to be solved once. The view pass combines both at full angular detail.
struct BoundaryLight { F4 solar,diffuse; };
template<bool First,bool Higher>
SG F4 integrate(const Grid& g,const Gas& gas,float h,float s,float v,float dot,int steps,
                BoundaryLight* boundary=nullptr) {
    const bool ground=v<horizonCos(h);
    const float end=ground?pathToGround(h,v):pathLength(h,v);
    const float r=PLANET+h;
    const Shadow shade=First?earthShadow(r,h,s,v,dot,end):Shadow{};
    const float rr=rayleighPhase(dot),mm=phase(.75f,dot);
    // Sample densely at closest approach. On a ray that starts above
    // the limb this point can lie strictly between the two endpoints.
    const float tangent=clampf(-r*v,0.f,end);
    const float left=-sqrtf(tangent);
    const float ds=(sqrtf(end-tangent)-left)/steps;
    V through=gray(1.f);
    F4 L{};
    float a=0.f,ozone=0.f;
    for(int i=1;i<=steps;++i) {
        const float u=left+i*ds;
        const float b=i==steps?end:clampf(tangent+u*fabsf(u),a,end);
        const float t=.5f*(a+b);
        const float z=clampf(altitude(h,v,t),0.f,TOP);
        const V mass=atmosphereDensity(z)*(b-a);
        const V tau=opticalDepth(gas,mass);
        const V tr=transmittance(tau);
        const V rScatter=gas.rayleigh*mass.x,mScatter=gas.scattering*mass.y;
        const float up=clampf((r*s+t*dot)/(PLANET+z),-1.f,1.f);
        F4 src{};
        if(First) {
            F4 beam{};
            if (shade.begin<b && shade.end>a) {
                if (shade.begin>a)
                    beam=scale(beamAt(g,gas,h,v,r*s,dot,.5f*(a+shade.begin)),(shade.begin-a)/(b-a));
                if (shade.end<b)
                    beam=sum(beam,scale(beamAt(g,gas,h,v,r*s,dot,.5f*(b+shade.end)),(b-shade.end)/(b-a)));
            } else if(up>=horizonCos(z)) beam=beamThrough(gas,solarColumns(g.columns,z,up));
            src=scale(beam,rScatter*rr+mScatter*mm);
        }
        a=b;
        if(Higher) {
            const float radial=clampf((r*v+t)/(PLANET+z),-1.f,1.f);
            src=sum(src,scale(sourceAt(g,z,up,radial,dot),rScatter+mScatter));
        }
        const float column=ozone+mass.z*collisionMean(tau.y,tr.y);
        L=sum(L,attenuate(src,through*exponentialAverage(tau,tr),column));
        ozone+=mass.z;
        through=through*tr;
        if(maximum(through)<1.e-7f) break;
    }
    if(ground) {
        const float u=clampf((r*s+end*dot)/PLANET,-1.f,1.f);
        F4 E{};
        if(First && u>0.f) E=scale(beamThrough(gas,solarColumns(g.columns,0.f,u)),u);
        const F4 diffuse=Higher?groundIrradiance(g,u):F4{};
        if(boundary) {
            boundary->solar=attenuate(E,through*(1.f/PI),ozone);
            boundary->diffuse=attenuate(diffuse,through*(1.f/PI),ozone);
        } else L=sum(L,attenuate(sum(E,diffuse),through*gas.soil*(1.f/PI),ozone));
    }
    return L;
}

template<bool Direct>
SG F4 transport(const Grid& g,int h,int s,int d) {
    const Direction a=ordinate(g,h,d);
    const float up=sunOf(g,s);
    const float dot=clampf(up*a.vertical+horizontal(up)*a.x,-1.f,1.f);
    return integrate<Direct,!Direct>(g,groupGas(g),heightOf(g,h),up,a.vertical,dot,g.segments);
}

// Isolate the smooth sky in solar coordinates. The final dome still resolves
// clouds, lightning, stars, the sun, bows and extension programs at its own resolution.
SG F4 viewAt(const Grid& g,int x,int y,BoundaryLight* boundary=nullptr,float sign=1.f) {
    const float u=x/float(g.width-1),v=y/float(g.height-1);
    const float angle=y<g.height?(.5f*PI)*v*(.4f+.6f*v):(-.5f*PI)*sq((y-g.height)/float(g.height/2));
    const float vertical=sinf(angle);
    const float dot=clampf(g.sun*vertical+horizontal(g.sun)*cosf(angle)*cosf(PI*u),-1.f,1.f);
    return integrate<true,true>(g,groupGas(g),g.eye,sign*g.sun,vertical,sign*dot,2*g.segments,boundary);
}
} // namespace atmosphere
