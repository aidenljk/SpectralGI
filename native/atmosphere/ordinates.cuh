#pragma once
#include "bands.cuh"
#include "planet.cuh"

// Successive scattering in a spherical, radially stratified atmosphere. The state
// is a function of radius, solar zenith, view zenith and relative azimuth. The
// sun and eye can both move without changing the solution.
namespace atmosphere {
// The three vector lanes transport independent wavelengths. A zero
// group count selects the portable three-channel reference problem.
SG Gas groupGas(const Grid& g) {
    if (!g.groups) return daylightGas(g.turbidity);
    const F4 a=g.band.medium[0],b=g.band.medium[1],c=g.band.medium[2];
    const V aerosol=vec(a.y,b.y,c.y)*aerosol550(g.turbidity);
    return {vec(a.x,b.x,c.x),aerosol,aerosol*.908f,vec(a.z,b.z,c.z),vec(a.w,b.w,c.w)};
}

struct Direction { float vertical,horizontal,x,z,weight; };
SG int directions(const Grid& g) { return g.zeniths*g.azimuths; }
SG int cells(const Grid& g) { return g.heights*g.suns; }
SG float heightOf(const Grid& g,int i) { return TOP*sq(i/float(g.heights-1)); }
SG float sunOf(const Grid& g,int i) {
    // Twilight needs half the samples. A small solar rotation moves the
    // shadow of the planet by multiple scale heights on a grazing ray.
    const float a=i/float((g.suns-1)/2)-1.f;
    return a<0.f?-TWILIGHT*powf(-a,POWER):sinf((.5f*PI)*a*a);
}
SG float horizontal(float mu) { return sqrtf(fmaxf(0.f,1.f-mu*mu)); }

// Split the two hemispheres at the actual tangent. The horizon remains on the
// same grid boundary at every height. Cosine spacing resolves both that jump
// and near-vertical directions. The weights integrate unity over the sphere.
SG Direction ordinate(const Grid& g,int h,int d) {
    const int n=g.zeniths/2, y=d/g.azimuths, a=d%g.azimuths;
    const float split=horizonCos(heightOf(g,h));
    const float start=y<n?-1.f:split, span=y<n?1.f+split:1.f-split;
    const float theta=((y%n)+.5f)*(PI/n);
    const float v=start+span*(.5f-.5f*cosf(theta)), r=horizontal(v);
    const float w=.5f*span*sinf(theta)*sinf(.5f*PI/n)/g.azimuths;
    const float angle=(a+.5f)*(PI/g.azimuths);
    return {v,r,r*cosf(angle),r*sinf(angle),w};
}

SG float rayleighPhase(float cosine) { return (3.f/(16.f*PI))*(1.f+cosine*cosine); }
SG Weight pairPhase(Direction a,Direction b) {
    // Both azimuths on the incoming ring have the same radiance, but generally
    // very different scattering angles. Average the two phase functions.
    const float c=a.vertical*b.vertical+a.x*b.x, q=a.z*b.z;
    return {2.f*PI*(rayleighPhase(c+q)+rayleighPhase(c-q)),
            2.f*PI*(phase(.75f,c+q)+phase(.75f,c-q))};
}

// Diagonal balancing of each discrete kernel preserves reciprocity as well as
// the white furnace. Dividing a row by its own integral would bias the reverse path.
SG Weight updateScale(const Grid& g,int h,int d,const Weight* scale) {
    const Direction a=ordinate(g,h,d);
    float r=0.f,m=0.f;
    for(int j=0;j<directions(g);++j) {
        const Direction b=ordinate(g,h,j);
        const Weight p=pairPhase(a,b);
        r+=b.weight*p.r*scale[j].r;
        m+=b.weight*p.m*scale[j].m;
    }
    return {sqrtf(scale[d].r/r),sqrtf(scale[d].m/m)};
}
SG Weight balanced(const Grid& g,int h,int i,int j,const Weight* scale) {
    const Direction a=ordinate(g,h,i), b=ordinate(g,h,j);
    const Weight p=pairPhase(a,b);
    return {p.r*scale[i].r*scale[j].r*b.weight,p.m*scale[i].m*scale[j].m*b.weight};
}
// xyz are radiances at three neighbouring wavelengths. The previously
// unused fourth component carries -dL/d(beta_ozone) at the middle one.
// This is the radiance-weighted ozone column over *all* orders. Every
// angular redistribution, ground return and interpolation is linear in L.
SG F4 sum(F4 x,F4 y) { return four(color3(x)+color3(y),x.w+y.w); }
SG F4 scale(F4 x,float a) { return four(color3(x)*a,x.w*a); }
SG F4 scale(F4 x,V a) { return four(color3(x)*a,x.w*a.y); }
SG F4 combine(F4 a,F4 b,float t) { return sum(scale(a,1.f-t),scale(b,t)); }
SG F4 attenuate(F4 x,V transmission,float ozone) {
    x.w+=ozone*x.y;
    return scale(x,transmission);
}
SG F4 mixture(const Gas& gas,float h,F4 r,F4 m) {
    const V mass=atmosphereDensity(h);
    const V ar=gas.rayleigh*mass.x, am=gas.scattering*mass.y,t=ar+am;
    const V inv=vec(1.f/fmaxf(t.x,1.e-20f),1.f/fmaxf(t.y,1.e-20f),1.f/fmaxf(t.z,1.e-20f));
    return scale(sum(scale(r,ar),scale(m,am)),inv);
}

// Linear interpolation over a unit cell contributes an average curvature
// error f'' * integral(t*(1-t)/2, t=0..1) = f''/12. Apply its leading
// correction on the grid once, before the linear angular convolution.
// Clamp overshoot at the planet shadow. Constant radiance is unchanged.
SG F4 solarSample(const Grid& g,int i,int sun) {
    F4 v=g.radiance[i];
    if(sun>0 && sun<g.suns-1) {
        const int stride=directions(g);
        const F4 neighbours=sum(g.radiance[i-stride],g.radiance[i+stride]);
        const F4 lap=sum(neighbours,scale(v,-2.f));
        v=sum(v,scale(lap,-1.f/12.f));
        v={fmaxf(v.x,0.f),fmaxf(v.y,0.f),fmaxf(v.z,0.f),v.y>0.f?v.w:0.f};
    }
    return v;
}

// Radiance is incoming along the ordinates, source is the expectation for a
// ray arriving from the eye, conditional on an actual scattering event.
SG F4 convolve(const Grid& g,const Gas& gas,int h,const F4* field,int d) {
    const int count=directions(g);
    const Weight* row=g.matrix+(h*count)*count+d;
    F4 r{},m{};
    for(int j=0;j<count;++j) {
        const Weight w=row[j*count];
        r=sum(r,scale(field[j],w.r));
        m=sum(m,scale(field[j],w.m));
    }
    return mixture(gas,heightOf(g,h),r,m);
}

struct Interval { int a; float f; };
SG Interval axis(float v,int n) {
    v=clampf(v,0.f,float(n-1));
    int a=min(int(v),n-2);
    return {a,v-a};
}
SG Interval solarAxis(const Grid& g,float s) {
    const float x=s<0.f?-powf(-s/TWILIGHT,1.f/POWER):sqrtf(asinf(sat(s))*(2.f/PI));
    return axis((x+1.f)*(.5f*(g.suns-1)),g.suns);
}
SG Interval zenithAxis(const Grid& g,float h,float mu) {
    const int half=g.zeniths/2;
    const float horizon=horizonCos(h);
    const float x=mu<horizon?(mu+1.f)/(horizon+1.f):(mu-horizon)/(1.f-horizon);
    const float y=acosf(clampf(1.f-2.f*x,-1.f,1.f))*(half/PI)+(mu<horizon?0.f:float(half));
    return axis(y-.5f,g.zeniths);
}
SG F4 linear(const F4* p,float f) { return combine(p[0],p[1],f); }
SG F4 angular(const Grid& g,const F4* p,Interval v,float a) {
    return combine(linear(p,a),linear(p+g.azimuths,a),v.f);
}
SG F4 bySun(const Grid& g,const F4* p,Interval s,Interval v,float a) {
    return combine(angular(g,p,v,a),angular(g,p+directions(g),v,a),s.f);
}
SG F4 sourceAt(const Grid& g,float h,float s,float mu,float dot) {
    const Interval z=axis(sqrtf(h*(1.f/TOP))*(g.heights-1),g.heights);
    const Interval v=zenithAxis(g,h,mu), u=solarAxis(g,s);
    const float radius=horizontal(s)*horizontal(mu);
    const float c=(dot-mu*s)/fmaxf(1.e-7f,radius);
    const Interval a=axis(acosf(clampf(c,-1.f,1.f))*(g.azimuths/PI)-.5f,g.azimuths);
    const F4* p=g.source+((z.a*g.suns+u.a)*g.zeniths+v.a)*g.azimuths+a.a;
    const F4 low=bySun(g,p,u,v,a.f),high=bySun(g,p+g.suns*directions(g),u,v,a.f);
    return combine(low,high,z.f);
}
SG F4 groundIrradiance(const Grid& g,float s) {
    auto u=solarAxis(g,s);
    return linear(g.irradiance+u.a,u.f);
}
// Project the angular scattering field at just this solar elevation.
// Paths only read this slice. The full iteration buffers can be released
// or reused for a different wavelength group.
SG void finiteSource(const Grid& g,int i,V moon={},float sunlight=1.f) {
    const int n=directions(g),h=i/n,d=i-h*n;
    const Gas gas=groupGas(g);
    const float altitude=heightOf(g,h);
    const V rho=atmosphereDensity(altitude);
    const V r=gas.rayleigh*rho.x,m=gas.scattering*rho.y;
    F4* record=g.view+localOffset(g.width,g.height,g.groups)-DIFFUSE;
    const auto solar=solarAxis(g,g.sun);
    const F4* p=g.source+(h*g.suns+solar.a)*n+d;
    F4 source=scale(combine(p[0],p[n],solar.f),sunlight);
    if(g.moon>0.f) {
        // Reflect the relative azimuth at fixed zenith. This combines
        // multiple scattering into one field in the solar coordinates.
        const auto lunar=solarAxis(g,-g.sun);
        const int reflected=d+g.azimuths-1-2*(d%g.azimuths);
        const F4* q=g.source+(h*g.suns+lunar.a)*n+reflected;
        source=sum(source,scale(combine(q[0],q[n],lunar.f),moon));
    }
    auto accumulate=[&](F4& target,F4 spectrum) {
        const V rgb=g.groups?projectMoments(g.band,spectrum):color3(spectrum);
        target=four(g.group?color3(target)+rgb:rgb,0.f);
    };
    F4* field=record+2*g.heights;
    if(d==0) {
        auto beam=[&](F4* dest,float up,V power) {
            if(up<horizonCos(altitude)) power=gray(0.f);
            const V column=solarColumns(g.columns,altitude,up);
            const V direct=transmittance(opticalDepth(gas,column))*power;
            const F4 key=four(direct,column.z*direct.y);
            accumulate(dest[2*h],scale(key,r));
            accumulate(dest[2*h+1],scale(key,m));
        };
        beam(record,g.sun,gray(sunlight));
        if(g.moon>0.f) beam(field+g.heights*n*(1+g.groups),-g.sun,moon);
    }
    accumulate(field[i],scale(source,r+m));
    if(g.groups) field[n*g.heights+i*g.groups+g.group]=source;
}
SG F4 incidentAtGround(const Grid& g,int sun) {
    const F4* field=g.radiance+sun*directions(g);
    F4 E{};
    for(int i=directions(g)/2;i<directions(g);++i) {
        Direction d=ordinate(g,0,i);
        E=sum(E,scale(field[i],d.weight*d.vertical));
    }
    return scale(E,4.f*PI);
}
} // namespace atmosphere
