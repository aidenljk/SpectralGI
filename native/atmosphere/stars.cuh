#pragma once
// Directional point sources live outside the filtered dome. The camera
// can integrate its own pixel footprint without blurring every reflection
// to a 1536-wide environment map. Flux is conserved as the spot widens.
namespace stellar {
SG float through(const SkyDome& sky,V d) {
    const auto p=skyUV(sky,d);
    if(const float* f=sky.airTransmission)
        return latLongScalar(p,f[p.a],f[p.b],f[p.c],f[p.d]);
    return sky.rain.table?1.f:latLongWeight(p,sky.map);
}

template<class Emit> SG bool observe(const StarMap& field,V d,float pixel,Emit emit) {
    const V q=vec(dot3(d,color3(field.hour0)),dot3(d,color3(field.hour6)),dot3(d,color3(field.north)));
    const float ra=atan2f(q.y,q.x);
    const float dec=atan2f(q.z,sqrtf(q.x*q.x+q.y*q.y));
    const int u=int(floorf(ra*(STAR_COLS/(2.f*PI))));
    const int v=max(0,min(int((dec+.5f*PI)*(STAR_ROWS/PI)),STAR_ROWS-1));
    const unsigned i=v*STAR_COLS+(unsigned(u)&(STAR_COLS-1));
    const unsigned first=field.ranges[i],last=field.ranges[i+1];
    if(first==last) return false;
    // Truncate the angular Gaussian at four sigma. In squared chord
    // distance, solid angle integrates to pi times the squared radius.
    const float sigma2=fminf(STAR_SIGMA*STAR_SIGMA+pixel*pixel*(1.f/12.f),STAR_RADIUS*STAR_RADIUS/16.f);
    bool any=false;
    for(unsigned j=first;j<last;++j) {
        const auto& star=field.records[j];
        const V delta=q-color3(star.direction);
        const float r2=dot3(delta,delta);
        if(r2>=16.f*sigma2) continue;
        const float weight=expf(-.5f*r2/sigma2)/((2.f*PI*.999664537f)*sigma2);
        emit(star,weight);
        any=true;
    }
    return any;
}

SG float extinction(V d) {
    // Broadband extinction and a smooth fade across the horizon.
    return smooth01(d.y*7.f)*expf(-.13f*(1.f/fmaxf(.05f,d.y)-1.f));
}
// S10 is the flux of one tenth-magnitude star spread uniformly
// over one square degree. Use the same zero point as the bright stars.
constexpr float S10=1.1e-6f*1.e-4f*(180.f/PI)*(180.f/PI);

SG V diffuseCell(unsigned q) {
    const V a=vec(float(q&255u),float((q>>8)&255u),float((q>>16)&255u))*(1.f/32.f);
    return (a*a)*(a*a);
}

// The diffuse equatorial field is sampled only in the weather bake.
// Its right ascension increases to the left. The central column has
// hour angle zero. The polar rows are constant around each pole.
SG V galaxy(const StarMap& field,V d) {
    if(!field.galaxy || d.y<=0.f) return gray(0.f);
    const float a=dot3(d,color3(field.hour0)),b=dot3(d,color3(field.hour6));
    const float z=dot3(d,color3(field.north));
    const float x=(.5f-atan2f(b,a)*(.5f/PI))*GALAXY_WIDTH-.5f;
    const float y=clampf((.5f-atan2f(z,sqrtf(a*a+b*b))/PI)*GALAXY_HEIGHT-.5f,0.f,float(GALAXY_HEIGHT-1));
    const int i=int(floorf(x)),j=min(int(y),GALAXY_HEIGHT-2);
    const int u=unsigned(i)&(GALAXY_WIDTH-1),v=unsigned(i+1)&(GALAXY_WIDTH-1);
    const auto* r=field.galaxy+j*GALAXY_WIDTH;
    const V upper=mix3(diffuseCell(r[u]),diffuseCell(r[v]),x-i);
    const V lower=mix3(diffuseCell(r[GALAXY_WIDTH+u]),diffuseCell(r[GALAXY_WIDTH+v]),x-i);
    return mix3(upper,lower,y-j)*(S10*extinction(d));
}

// Broad airglow and sunlight scattered by interplanetary dust. The
// game's orbital plane stands in for the ecliptic. There is no local
// calendar, pollution model or clock for the solar activity cycle.
SG V nightBackground(V d,V sun) {
    const float h=sat(d.y);
    const float pole=(d.z*sun.y-d.y*sun.z)*rsqrtf(fmaxf(1.e-16f,sun.y*sun.y+sun.z*sun.z));
    const float dust=140.f-90.f*fminf(.8660254f,fabsf(pole));
    // Approximate a thin emitting shell 90 km above the surface. A
    // finite horizon air mass avoids a divergent plane-parallel path.
    constexpr float r=6371.f/(6371.f+90.f);
    const float layer=rsqrtf(1.f-r*r*(1.f-h*h));
    const float transmission=expf(-.13f*(rsqrtf(.0064f+.9936f*h*h)-1.f));
    const V gas=vec(.82f,1.062f,.91f)*(205.f*layer);
    const V zodiacal=vec(1.06f,.993f,.89f)*dust;
    return (gas+zodiacal)*(S10*transmission*(d.y<0.f?1.f-.63f*smooth01(-d.y*3.f):1.f));
}

SG V projection(const StarMap& field,V d,float pixel) {
    V result=gray(0.f);
    if(!observe(field,d,pixel,[&](const StarEntry& a,float w) {
        result=result+color3(a.radiance)*w;
    })) return result;
    return result*extinction(d);
}
#if defined(SPECTRALGI_OPTIX)
static __device__ __noinline__
#else
SG
#endif
V display(const SkyDome& sky,V d,float pixel) {
    const V rgb=projection(sky.stars,d,pixel);
    if(!(maximum(rgb)>0.f)) return gray(0.f);
    return rgb*(sky.stars.intensity*through(sky,d));
}
SG bool visible(const SkyDome& sky,V d) {
    return sky.stars.ranges && !sky.stars.baked && d.y>0.f && !lunar::occulted(sky.moon,d);
}

// Solid angle of a rectilinear pixel scales as cos^3 off axis.
SG float footprint(const float* camera,V d,int width,int height) {
    const float z=sat(dot3(d,read3(camera+3)));
    return 2.f*camera[12]*sqrtf(camera[13]*z*z*z/(float(width)*height));
}
} // namespace stellar
