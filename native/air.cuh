#pragma once
#include "atmosphere/finite.cuh"

namespace atmosphere {
SG V opticalDepth(V columns) {
    return opticalDepth(daylightGas(params.camera[C_TURBIDITY]),columns);
}

#ifdef SPECTRALGI_REALTIME
extern "C" __global__ void __raygen__airColumns() {
    const auto id=optixGetLaunchIndex();
    params.sky.columns[id.y*AIR_X+id.x]=four(columnsAt(id.x,id.y),0.f);
}
#endif
SG V diffuseSky() { return color3(params.sky.columns[DIFFUSE]); }
SG float cameraAltitude() { return clampf((params.camera[1]-60.f)*.001f,.001f,60.f); }
SG float rainLevel() { return sat(params.camera[C_RAIN]); }
SG float thunder() { return sat(params.camera[C_THUNDER]); }
SG float flash() { return sat(params.camera[C_FLASH]); }
// Use the projected solar direction for azimuth. A dot product of the
// full directions becomes ill-conditioned near the zenith.
struct SkyPoint { int index,width; float u,v; };
SG SkyPoint skyPoint(V d,V s) {
    const int w=params.sky.detailed?PHOTO_W:LIVE_W,h=params.sky.detailed?PHOTO_H:LIVE_H;
    const float q=(d.x*d.x+d.z*d.z)*(s.x*s.x+s.z*s.z);
    const float c=(d.x*s.x+d.z*s.z)*rsqrtf(fmaxf(q,1.e-20f));
    const float u=acosf(clampf(c,-1.f,1.f))*((w-1)/PI);
    if(d.y<0.f && maximum(read3(params.camera+C_GROUND))>0.f) {
        const float v=sqrtf(asinf(sat(-d.y))*(2.f/PI))*(h/2);
        const int x=min(int(u),w-2),y=min(int(v),h/2-1);
        const int groups=params.sky.detailed?PHOTO_GROUPS:LIVE_GROUPS;
        return {w*h*(1+groups)+y*w+x,w,u-x,v-y};
    }
    const float a=asinf(sat(d.y))*(2.f/PI);
    const float v=sat((sqrtf(.04f+.6f*a)-.2f)/.6f)*(h-1);
    const int x=min(int(u),w-2),y=min(int(v),h-2);
    return {y*w+x,w,u-x,v-y};
}
SG V skyView(SkyPoint a,int offset=0) {
    const F4* p=params.sky.columns+VIEW+a.index+offset;
    return mix3(mix3(color3(p[0]),color3(p[1]),a.u),
                mix3(color3(p[a.width]),color3(p[a.width+1]),a.u),a.v);
}
// Missing geometry is never intersectable. On escape from a bounded
// landscape, the unresolved surface is behind an optically thick horizon
// layer. Its illumination tends from the horizontal field to the cosine
// mean of the sky. A ground-only probe has no finite visibility limit.
struct Continuation { float surface,limb,mean; };
SG Continuation continuation(float elevation) {
    if (elevation>=0.f || params.camera[C_HORIZON]<=0.f) return {1.f,0.f,0.f};
    const float slope=-elevation;
    const float limb=expf(-slope*(8.f+2.f*params.camera[C_TURBIDITY]));
    const float surface=slope*(.40f-.18f*sat(params.camera[C_RAIN]))*(1.f-limb);
    return {surface,limb,1.f-limb-surface};
}
SG SkyPoint limbPoint(SkyPoint p) { return {p.index%p.width,p.width,p.u,0.f}; }
SG bool moonlit() {
    return params.sky.moon.values && params.sky.moon.phase!=4 && params.camera[C_MOON]>0.f;
}
// In a two-source projection the twilight cutoff has already been
// applied to the solar component before adding the lunar radiance.
SG float skyFade(float sunY) { return moonlit()?1.f:twilightFade(sunY); }
SG float desaturation() { return rainLevel()*(.52f+.24f*thunder()); }
SG float skyAttenuation() { return (1.f-.66f*rainLevel())*(1.f-.63f*thunder()); }
SG V nonnegative(V x) {
    return vec(fmaxf(0.f,x.x),fmaxf(0.f,x.y),fmaxf(0.f,x.z));
}
// Scenes without a ground estimate use the horizontal field below the
// horizon. Retain the same transfer spectrum as the upper hemisphere.
SG float horizonGain(float y) {
    return mix1(1.f,.39f,smooth01(-y*2.9f));
}
SG float groundSun(V d,V s) {
    const float h=cameraAltitude();
    const float km=d.y<horizonCos(h)?pathToGround(h,d.y):0.f;
    const V p=read3(params.camera)+d*(1000.f*km);
    return cloudT(p,moonlit()?-s:s)*(1.f-.86f*rainLevel());
}
SG V groundLight(SkyPoint a,float lit) {
    const int n=a.width*(1+(params.sky.detailed?PHOTO_H:LIVE_H)/2);
    return nonnegative(skyView(a,n))*lit+nonnegative(skyView(a,2*n));
}
SG V airRadiance(V d,V s) {
    const SkyPoint a=skyPoint(d,s);
    V sky=nonnegative(skyView(a));
    if(d.y<0.f) {
        const V ground=read3(params.camera+C_GROUND);
        if(maximum(ground)>0.f) {
            // The lower view integrates to the first spherical intersection.
            // The measured ground albedo only acts on light that reaches it.
            // The last leg, including direct and diffuse extinction, was
            // integrated at every atmospheric wavelength by the view kernel.
            const Continuation c=continuation(d.y);
            const V boundary=groundLight(a,groundSun(d,s));
            sky=(sky+ground*boundary)*c.surface + nonnegative(skyView(limbPoint(a)))*c.limb
                + nonnegative(diffuseSky())*(c.mean/PI);
        } else sky=sky*horizonGain(d.y);
    }
    sky=sky*skyFade(s.y);
    const float haze=desaturation();
    sky=mix3(sky,vec(.87f,.95f,1.f)*luminance(sky),haze);
    return sky*skyAttenuation();
}
// User-authored skies, the homogeneous haze integrator and underwater
// media supply their own camera transport. Escapes already use the dome.
SG bool localAir() {
    return (unsigned(params.camera[C_FEATURES])&AERIAL_PERSPECTIVE) && params.sky.map &&
        params.camera[C_HAZE]<=0.f && params.camera[C_UNDERWATER]<.5f && !(params.flags&SUN_ONLY) &&
        !graphics::active(params.shaders,graphics::Sky) && !graphics::active(params.shaders,graphics::Key) &&
        !graphics::active(params.shaders,graphics::Illuminant);
}
SG float directAir(V position,V light) {
    return cloudT(position,light)*(1.f-.86f*rainLevel());
}
SG float diffuseAir(V light) { return skyFade(light.y)*skyAttenuation(); }

#ifdef SPECTRALGI_REALTIME
// The live RGB pass uses projected source coefficients. The offline
// walk evaluates each transported wavelength and its extinction directly.
struct RgbAir { V light,through; };
SG RgbAir aerialRgb(V d,float distance,float front) {
    const V s=sun();
    const float km=distance*.001f;
    const Cell p=atmosphereCell(cameraAltitude(),d.y,s.y,dot3(d,s),0.f,km);
    const V tau=opticalDepth(p.mass),tr=transmittance(tau);
    const V mid=cameraOrigin()+d*(.5f*distance);
    const float gain=diffuseAir(s);
    if(!(gain>0.f) || !openToRain(params.waves.surface,mid)) return {gray(0.f),tr};
    const Slice field=localField(params.sky.columns,params.sky.detailed);
    const float lunar=moonlit()?directAir(mid,-s):0.f;
    const V light=nonnegative(localRgb(field,p,directAir(mid,s),lunar));
    return {light*exponentialAverage(tau,tr)*(gain*.5f*(1.f+front)),tr};
}
#endif
SG float rnd(unsigned x) { return float(hash32(x)>>8)*(1.f/16777216.f); }
SG float noise1(float x) {
    const float i=floorf(x);
    return mix1(rnd(unsigned(int(i))),rnd(unsigned(int(i)+1)),smooth01(x-i));
}
SG V stars(V d) {
    if(lunar::occulted(params.sky.moon,d)) return gray(0.f);
    // A sky replacement owns the entire RGB result, including its
    // stars. Otherwise evaluate the catalogue at the actual ray angle.
    if(unsigned(params.camera[C_FEATURES])&STELLAR_SKY) {
        const StarMap& field=params.sky.stars;
        if(!field.ranges || d.y<=0.f) return gray(0.f);
        V diffuse=stellar::galaxy(field,d);
        if(field.baked) diffuse=diffuse+stellar::projection(field,d,PI/params.sky.height);
        return diffuse*params.camera[C_STARS];
    }
    // Fixed angular cells with sub-cell positions, a soft finite footprint and stable colour temperatures.
    if (d.y<=0.f) return gray(0.f);
    const float x=atan2f(d.z,d.x)*(.5f/PI)+.5f;
    const float y=asinf(sat(d.y))*(1.f/PI);
    V l=gray(0.f);
    for (int j=0;j<2;++j) {
        const float n=j?288.f:96.f;
        const float u=x*n,v=y*n;
        const unsigned i=unsigned(floorf(u))+unsigned(floorf(v))*4099u+213107u*j;
        const float b=rnd(i);
        if (b<(j?.91f:.85f)) continue;
        const float U=u-floorf(u)-(.2f+.6f*rnd(i+53)),Vv=v-floorf(v)-(.2f+.6f*rnd(i+177));
        const float power=j?.031f:.085f;
        const float q=(U*U+Vv*Vv)*(j?155.f:940.f);
        const V color=mix3(vec(.52f,.72f,1.f),vec(1.f,.75f,.48f),rnd(i+93));
        l=l+color*(power*expf(-q)*sq(b)*sat(1.15f-d.y));
    }
    return l*(smooth01(d.y*6.f)*params.camera[C_STARS]);
}

SG V aurora(V d) {
    if (d.y<=.015f || params.camera[C_AURORA]<=0.f) return gray(0.f);
    // Folded curtains of an optically thin emission layer. Sample successive heights so the
    // upper, violet border and the bright green lower rays separate naturally with viewing angle.
    V sum=gray(0.f);
    const float time=params.camera[C_TIME]*.094f;
    const int steps=params.sky.detailed?92:58;
    const float x=d.x/fmaxf(.055f,d.y),z=d.z/fmaxf(.055f,d.y);
    for(int j=0;j<steps;++j) {
        const float h=(j+.5f)/steps;
        const float u=x*(.78f+.65f*h)+.12f*h, v=z*(.78f+.65f*h);
        const float fold=.51f*sinf(1.45f*u+time)+.21f*sinf(3.75f*u-.7f*time)+.12f*sinf(6.2f*u+.4f*time);
        const float line=v-fold+.24f*u;
        const float ribbon=expf(-sq((line-1.25f)*10.f))+.75f*expf(-sq((line+1.86f)*11.f))
                          +.35f*expf(-sq((line-.82f)*19.f));
        if (ribbon<1.e-4f) continue;
        const float phase=u+.22f*v;
        const float beams=(.25f+.75f*noise1(43.f*phase+2.f*time))*(.4f+noise1(11.f*phase-time));
        const float mask=smooth01((h-.10f*noise1(phase*2.f+time))*35.f)*expf(-h*3.3f);
        const V rgb=mix3(vec(.085f,1.f,.52f),vec(.78f,.19f,1.f),smooth01((h-.27f)*1.95f));
        sum=sum+rgb*(beams*ribbon*mask);
    }
    return sum*(.19f*params.camera[C_AURORA]*smooth01(d.y*7.f)/(steps*fmaxf(.38f,d.y)));
}
SG bool calibratedNight() {
    return (unsigned(params.camera[C_FEATURES])&(LUNAR_PROFILE|STELLAR_SKY))!=0;
}
SG V darkRadiance(V d,V s) {
    const float height=sat(d.y),cosine=sat(dot3(d,-s));
    // Legacy captures used an analytic halo. Phase-aware scenes already
    // include the lunar orders in the wavelength-dependent air solution.
    const float moon=params.sky.moon.values?0.f:sat(params.camera[C_MOON]);
    const V deep=calibratedNight()?stellar::nightBackground(d,s):
            vec(.00052f,.00116f,.00285f)*(.58f+.42f*sqrtf(height));
    const V halo=vec(.62f,.78f,1.f)*((.00055f+.014f*powf(cosine,16.f)+.035f*powf(cosine,260.f))*moon);
    // A point source is swamped by the twilight before the dark-sky
    // floor vanishes. Keep the lunar halo separate from the stars.
    const float contrast=smooth01((-s.y-.042f)*9.5f);
    const V emission=(stars(d)+aurora(d))*(contrast*(1.f-.94f*rainLevel()));
    return (deep+halo+emission)*(1.f-.62f*rainLevel());
}
} // namespace atmosphere
