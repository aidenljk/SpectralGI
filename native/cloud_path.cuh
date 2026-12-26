#pragma once
#include "air.cuh"
#include "rain_light.cuh"

// Camera-segment transfer shared by the dome, live view, CPU and GPU offline
// integrators. It never consumes a dimension of the path's sample stream.
namespace atmosphere {
#ifdef SPECTRALGI_OPTIX
SG float4 volume(V p) { return tex3D<float4>(params.sky.cloud,p.x,p.y,p.z); }
#else
// Emulate CUDA normalised, linearly filtered, repeating RGBA8. Texture
// interpolation coefficients use eight fractional bits on the hardware.
SG float4 volume(V p) {
    p=p*float(CLOUD_DIM)-gray(.5f);
    const int x=int(floorf(p.x)),y=int(floorf(p.y)),z=int(floorf(p.z)),mask=CLOUD_DIM-1;
    auto fraction=[](float f) { return floorf(f*256.f+.5f)*(1.f/256.f); };
    const float dx=fraction(p.x-x),dy=fraction(p.y-y),dz=fraction(p.z-z);
    float4 v{};
    for(int k=0;k<2;++k) for(int j=0;j<2;++j) for(int i=0;i<2;++i) {
        const unsigned raw=params.sky.noise[((x+i)&mask)+CLOUD_DIM*(((y+j)&mask)+CLOUD_DIM*((z+k)&mask))];
        const float w=(i?dx:1.f-dx)*(j?dy:1.f-dy)*(k?dz:1.f-dz)*(1.f/255.f);
        v.x+=w*(raw&255); v.y+=w*((raw>>8)&255); v.z+=w*((raw>>16)&255); v.w+=w*(raw>>24);
    }
    return v;
}
#endif
struct Layer {
    V origin,light,direct,ambient,fillBeam;
    float low,high,scale,inv,shearX,shearZ,extinction,overcast;
    float beamGain,skyGain,projectedGain;
};
SG Layer cloudLayer(V s,bool spectralSegment=false,bool defer=false) {
    Layer c{};
    // Lightning can hit a finite segment with no cloud volume. Such CPU
    // scenes have the channel and air coefficients but no cloud solar LUT.
    if (!params.sky.cloud) return c;
    const float rain=rainLevel(),storm=thunder();
    const float height=clampf(params.camera[C_THICKNESS],4.f,512.f)*(1.f+.5f*storm);
    c.low=params.camera[C_CLOUD_BASE]-params.camera[1]-28.f*rain;
    c.high=c.low+height;
    c.inv=1.f/height;
    c.scale=params.sky.scale;
    const float tilt=.009f+.0034f*clampf(params.camera[C_SPEED],0.f,9.f);
    c.shearX=tilt*cosf(params.camera[C_WIND]);
    c.shearZ=tilt*sinf(params.camera[C_WIND]);
    c.extinction=(8.75f+3.25f*rain+2.f*storm)*c.inv;
    c.overcast=rain;
    // Backtrace a rising parcel through the periodic turbulence.
    const float cycles=3.f*params.sky.convection;
    c.origin=vec(params.sky.u,.137f-(cycles-floorf(cycles)),params.sky.v);
    // The direct and hemispherical components come from the same
    // atmosphere as the clear background. Apply phase functions only
    // to the directional component. The physical moon has its own
    // incident spectrum above the deck. Keep the older RGB fill only
    // when replaying a uniform legacy disc.
    const V beam=color3(params.sky.columns[DECK]);
    const float moon=params.sky.moon.values?0.f:sat(params.camera[C_MOON]);
    const float night=smooth01(-s.y*9.f);
    const bool lit=maximum(beam)>0.f;
    c.light=lit && !moonlit()?s:-s;
    c.beamGain=lit?1.f-.42f*rain:0.f;
    c.skyGain=skyFade(s.y)*(1.f-.33f*rain)*(1.f-.43f*storm)/PI;
    c.direct=vec(.70f,.82f,1.1f)*(.022f*moon*night);
    const V fill=calibratedNight()?vec(.91f,1.04f,.94f)*(340.f*stellar::S10):
            vec(.0022f,.0036f,.0063f)*(.44f+.56f*moon);
    c.ambient=fill*night
             +vec(.60f,.72f,1.f)*(flash()*(params.camera[C_STRIKE_POWER]>0.f?.055f:1.75f));
    // The dome and the RGB preview carry the projected daylight. A
    // finite spectral segment develops that part through its sensor.
    c.fillBeam=c.direct;
    if(!spectralSegment) {
        c.projectedGain=defer?0.f:c.beamGain;
        c.direct=c.direct+beam*c.beamGain;
        c.ambient=c.ambient+nonnegative(diffuseSky())*c.skyGain;
    }
    return c;
}
// The chart is periodic in the same wind-advected coordinates as the
// turbulence. The CPU uses the GPU's chart with CUDA's 8-bit interpolation weights.
SG V fieldAt(float u,float v) {
#ifdef SPECTRALGI_OPTIX
    const float4 texel=tex2D<float4>(params.sky.chart,u,v);
    return vec(texel.x,texel.y,texel.z);
#else
    const float fx=u*CLOUD_CHART-.5f, fy=v*CLOUD_CHART-.5f;
    const int x=int(floorf(fx)), y=int(floorf(fy)), mask=CLOUD_CHART-1;
    const float tx=floorf((fx-x)*256.f+.5f)*(1.f/256.f);
    const float ty=floorf((fy-y)*256.f+.5f)*(1.f/256.f);
    V result=gray(0.f);
    for (int j=0;j<2;j++) for (int i=0;i<2;i++) {
        const unsigned c=params.sky.field[((x+i)&mask)+CLOUD_CHART*((y+j)&mask)];
        const float weight=(i?tx:1.f-tx)*(j?ty:1.f-ty)*(1.f/255.f);
        result=result+vec(float(c&255),float((c>>8)&255),float((c>>16)&255))*weight;
    }
    return result;
#endif
}
template<bool shadow> SG float density(const Layer& c,V p) {
    const float z=(p.y-c.low)*c.inv;
    if (z<=0.f || z>=1.f) return 0.f;
    const float u=c.origin.x+p.x*c.scale-c.shearX*z, v=c.origin.z+p.z*c.scale-c.shearZ*z;
    const V local=fieldAt(u,v);
    if(local.x<=0.f) return 0.f;
    const float tower=local.y;
    const float height=.36f+.64f*tower;
    if(z>=height) return 0.f;
    // Broad lift below the inversion. The core balloons outwards in rising air.
    const V at=vec(u,c.origin.y+.111f*z,v);
    const float4 n=volume(at);
    const float floor=(.04f+.12f*c.overcast)*smooth01(.48f+1.4f*(.5f-n.x)+.74f*(.47f-n.y));
    if(z<=floor) return 0.f;
    const float h=(z-floor)/(height-floor);
    const float humidity=local.x;
    const float bank=.85f*(n.x-.50f)+.47f*(n.y-.47f)+.18f*(n.z-.46f);
    const float bottom=.25f*sq(1.f-sat(h*5.5f));
    const float top=sq(h)*(.25f-.17f*tower)+.22f*sq(sq(h));
    float body=bank+.73f*(humidity-.458f)-c.overcast*.075f-bottom-top;
    if(body<-.13f || local.z<=0.f) return 0.f;
    // Small billows near the inversion. Subtract high-frequency erosion near cloud edges.
    const float4 r=volume(at*4.f);
    body+=(r.y-.48f)*(.245f+.155f*tower)+.12f*(r.z-.5f);
    if(!shadow && body<.3f) body+=(volume(at*14.f).z-.51f)*.162f;
    const float envelope=smooth01(h*12.f)*smooth01((1.f-h)*7.f);
    return smooth01(body*5.1f)*envelope*smooth01(humidity*5.f)*local.z*1.33f;
}
SG float selfShadow(const Layer& c,V p) {
    const auto& tile=params.sky.shadow;
    // Camera-relative coordinates avoid a large world-space subtraction.
    // The tile already integrates the entire column along the key. At a
    // low sun this includes banks far beyond the old short shadow ray.
    if(tile.samples && c.light.y>.001f) {
        const auto at=cloud::project(tile,p,c.light,c.low,c.origin.x,c.origin.z);
        const float top=cloud::opticalDepth(cloud::value(tile,at,1));
        const float bottom=cloud::opticalDepth(cloud::value(tile,at,0));
        float correction=0.f;
        if(params.sky.detailed) {
            const float dl=1.f/(c.inv*tile.layers*c.light.y);
            const float up=density<false>(c,p+c.light*(.5f*(1.f-at.height)*dl));
            const float down=density<false>(c,p-c.light*(.5f*at.height*dl));
            correction=(up-down)*c.extinction*dl;
        }
        return cloud::remaining(top,bottom,at.height,correction);
    }
    // Grazing or below-horizon beam without a usable vertical projection.
    // Bound the path on the periodic slab even for a horizontal direction.
    const float h=c.light.y<0.f?p.y-c.low:c.high-p.y;
    const float reach=fminf(12.f/c.inv,h/fmaxf(.001f,fabsf(c.light.y)));
    float tau=0.f,previous=0.f;
    const int steps=params.sky.detailed?32:8;
    for(int i=1;i<=steps;i++) {
        const float t=reach*sq(i/float(steps));
        const V q=p+c.light*(.5f*(previous+t));
        tau+=density<false>(c,q)*(t-previous)*c.extinction;
        previous=t;
        if(tau>36.f) return 36.f;
    }
    return tau;
}
#include "lightning_air.cuh"

SG bool cloudSpan(const Layer& c,V d,float& first,float& last) {
    if (!params.sky.cloud) return false;
    if (fabsf(d.y)<1.e-7f) { first=0.f; last=4200.f; return c.low<0.f && c.high>0.f; }
    const float y=d.y;
    const float a=c.low/y,b=c.high/y;
    first=fmaxf(0.f,fminf(a,b));
    last=fminf(4200.f,fmaxf(a,b));
    return first<last;
}
// Affine map B -> L + T B. T includes the horizon blend, so this also
// matches the background term when a ray ends *inside* the cloud bank.
SG F4 transfer(const Layer& c,V d,float limit=4200.f,CloudFactors* daylight=nullptr,
               float* parallax=nullptr) {
    if(daylight) *daylight={};
    if(parallax) *parallax=0.f;
    float start,end;
    const bool crossed=cloudSpan(c,d,start,end) && start<limit;
    const bool bolt=luminousStroke();
    V light=gray(0.f);
    if (bolt && params.camera[C_UNDERWATER]<=0.f)
        light=airFlash(d,fminf(4200.f,crossed?start:limit));
    if (!crossed) return four(light,1.f);
    end=fminf(end,limit);
    const float mu=clampf(dot3(d,c.light),-1.f,1.f);
    // Higher orders retain the broad empirically fitted lobes. Liquid
    // water resolves the first order separately for each wavelength.
    const auto& drops=params.sky.drops;
    const float p0=drops.table?0.f:.79f*phase(.73f,mu)+.21f*phase(-.26f,mu);
    const float p1=.33f*phase(.34f,mu);
    // Geometric spacing depends on travel from entry, never the far intersection.
    // With the eye in a cloud, rays near the horizon must resolve nearby extinction
    // even when the far end of the interval is kilometres away.
    float from=start;
    const float step=params.sky.detailed?0.0048f:0.01f;
    float stride=step*(1.f/c.inv+.125f*start);
    const float growth=2.f*step;
    float through=1.f,background=0.f,beam=0.f,sky=0.f,first=0.f;
    float moment=0.f;
    const float rain=rainLevel(),storm=thunder();
    const float air=.00032f+.00059f*rain;
    // Haze is front-to-back with the cloud opacity so the distant layer merges with the sky.
    for(int i=0;from<end && i<1200;++i) {
        const float dt=fminf(stride,end-from);
        const float t=from+.5f*dt;
        from+=dt;
        stride*=1.f+growth;
        const V p=d*t;
        const float rho=density<false>(c,p);
        if (rho<=.00001f) continue;
        const float ds=rho*c.extinction*dt, trans=expf(-ds);
        const float depth=selfShadow(c,p);
        const float z=(p.y-c.low)*c.inv;
        // Preserve more of the higher orders than of the first one as storm depth grows.
        const float single=expf(-depth);
        const float multi=expf(-.28f*depth);
        const float broad=expf(-.09f*depth);
        const float edge=1.f-expf(-2.f*(rho+.04f)*(.9f+2.5f*z));
        const float powder=mix1(.59f+.53f*edge,1.f,smooth01(mu));
        const float scattered=p0*single+powder*(p1*multi+.014f*broad);
        const float skyView=(.18f+.77f*smooth01(z*1.55f)+.16f*multi)*(1.f-.28f*rho);
        const float rainLoss=1.f-.52f*rain-.13f*storm;
        const float view=expf(-t*air)*smooth01((4200.f-t)*.001f);
        const float w=through*(1.f-trans);
        background+=w*(1.f-view);
        moment+=(w*view)*t;
        if(drops.table) first+=(w*view)*(single*rainLoss);
        beam+=(w*view)*(scattered*rainLoss);
        sky+=(w*view)*skyView;
        if(bolt) light=light+cloudFlash(c,p,d)*(w*view);
        through*=trans;
        if (through<(params.sky.detailed?.00004f:0.0008f)) break;
    }
    if(daylight) *daylight={beam*c.beamGain,sky*c.skyGain,first*c.beamGain};
    if(parallax) {
        // Collapse the distribution of visible opacity along this ray.
        // Clear sky is stationary. Bound parallax in very thin layers
        // and where the first event is almost at the eye.
        const float a=sat(1.f-(through+background));
        const float floorDepth=fmaxf(10.f,.28f/c.inv);
        *parallax=a/fmaxf(floorDepth*a,moment+.025f*floorDepth);
    }
    // The optical depth and scattering angle are common to all bands.
    // Legacy moon fill follows a neutral projection. Real illumination
    // is already projected through the live sky or resolved per lane.
    if(first>0.f && (maximum(c.fillBeam)>0.f || c.projectedGain>0.f)) {
        const auto a=cloudDrops::angle(d,c.light,drops.ice);
        if(c.projectedGain>0.f)
            light=light+cloudDrops::rgb(drops.projected,a)*(first*c.projectedGain);
        if(maximum(c.fillBeam)>0.f)
            light=light+c.fillBeam*cloudDrops::rgb(drops.table->neutral,a)*first;
    }
    return four(light+c.direct*beam+c.ambient*sky,sat(through+background));
}

// Do not march the sky twice. Only a *finite* first event can be in front
// of, inside or behind the cloud layer. Escapes already use the baked dome.
SG bool intersects(V d,float distance) {
    if (!(distance>0.f)) return false;
    if (luminousStroke() && params.camera[C_UNDERWATER]<=0.f) return true;
    if (rainbow::intersects(d)) return true;
    if (!params.sky.cloud) return false;
    const float lo=params.camera[C_CLOUD_BASE]-28.f*rainLevel()-params.camera[1];
    const float hi=lo+clampf(params.camera[C_THICKNESS],4.f,512.f)*(1.f+.5f*thunder());
    const float dy=distance*d.y;
    return lo<fmaxf(0.f,dy) && hi>fminf(0.f,dy);
}

#if defined(SPECTRALGI_OPTIX) && !defined(SPECTRALGI_REALTIME)
static __device__ __noinline__
#else
static inline __device__
#endif
F4 segment(V d,float distance,CloudFactors* daylight=nullptr) {
    const F4 front=transfer(cloudLayer(sun(),daylight!=nullptr),d,distance,daylight);
    if(!rainbow::intersects(d)) return front;
    return four(color3(front)+rainbow::foreground(d,distance),front.w);
}
} // namespace atmosphere
