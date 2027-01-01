#pragma once
// Bake a periodic density field, projected sun transmission, and the directional sky.
#include "cloud_path.cuh"

namespace atmosphere {
SG unsigned noiseKey(int x,int y,int z,int n) {
    return unsigned(x&(n-1))+unsigned(y&(n-1))*251u+unsigned(z&(n-1))*62773u;
}
SG float valueNoise(V p,int n) {
    p=p*float(n);
    const int x=int(p.x), y=int(p.y), z=int(p.z);
    const float dx=smooth01(p.x-x),dy=smooth01(p.y-y),dz=smooth01(p.z-z);
    float value=0;
    for(int j=0;j<2;++j) for(int k=0;k<2;++k) {
        const float a=rnd(noiseKey(x,y+j,z+k,n)),b=rnd(noiseKey(x+1,y+j,z+k,n));
        value+=mix1(a,b,dx)*(j?dy:1.f-dy)*(k?dz:1.f-dz);
    }
    return value;
}
SG float cellNoise(V p,int n) {
    p=p*float(n);
    const int x=int(p.x), y=int(p.y), z=int(p.z);
    float nearest=1.f;
#pragma unroll 1
    for(int k=-1;k<=1;++k) for(int j=-1;j<=1;++j) for(int i=-1;i<=1;++i) {
        const unsigned q=noiseKey(x+i,y+j,z+k,n);
        const V v=vec(x+i+.1f+.8f*rnd(q),y+j+.1f+.8f*rnd(q+17),z+k+.1f+.8f*rnd(q+59))-p;
        nearest=fminf(nearest,dot3(v,v));
    }
    return 1.f-sqrtf(nearest);
}
SG unsigned pack(float x) { return unsigned(sat(x)*255.f+.5f); }
extern "C" __global__ void __raygen__cloudVolume() {
    const auto id=optixGetLaunchIndex();
    const V p=vec(id.x+.5f,id.y%CLOUD_DIM+.5f,id.y/CLOUD_DIM+.5f)*(1.f/CLOUD_DIM);
    const float a=valueNoise(p,4),b=valueNoise(p,8),c=valueNoise(p,16),d=valueNoise(p,32);
    const float w=cellNoise(p,8),u=cellNoise(p,16),v=cellNoise(p,32);
    const float base=.47f*a+.27f*b+.16f*c+.10f*d;
    const float body=.55f*w+.30f*u+.15f*v;
    const float detail=.45f*u+.35f*v+.20f*d;
    const float shape=.64f*a+.26f*b+.10f*w;
    params.sky.noise[id.x+id.y*CLOUD_DIM]=pack(base)|(pack(body)<<8)|(pack(detail)<<16)|(pack(shape)<<24);
}
// Bake the optional extension once per chart. The three channels are
// moisture, convective depth and liquid water content, all in [0,1].
extern "C" __global__ void __raygen__cloudField() {
    const auto id=optixGetLaunchIndex();
    const float u=(id.x+.5f)/CLOUD_CHART,v=(id.y+.5f)/CLOUD_CHART;
    // Moisture and lift evolve on a longer timescale than the billows.
    const float4 h=volume(vec(u,.294f-params.sky.convection,v));
    const float rain=rainLevel();
    const float cover=mix1(sat(params.camera[C_COVER]),.95f,smooth01(rain));
    const float wet=sat(cover+.72f*(h.w-.5f)+.22f*(h.z-.5f))*smooth01(5.f*cover);
    const float lifting=smooth01(.49f+1.12f*(h.w-.5f)+.55f*(h.y-.46f)+.26f*rain);
    V field=vec(wet,lifting,sat(.75f+.46f*(h.y-.42f)));
    if (graphics::active(params.shaders,graphics::Cloud)) {
        graphics::Inputs in{};
        in.uv=vec(u,v,0.f);
        in.value=field;
        field=graphics::bound(graphics::evaluate(params.shaders,graphics::Cloud,in),0.f,1.f);
    }
    params.sky.field[id.x+id.y*CLOUD_CHART]=pack(field.x)|(pack(field.y)<<8)|(pack(field.z)<<16);
}
// One vertical optical-depth integral per shadow texel. The directional dome,
// direct-light samples and emitted photons all use the same periodic density.
extern "C" __global__ void __raygen__cloudTransmission() {
    const auto id=optixGetLaunchIndex();
    const CloudShadow& tile=params.sky.shadow;
    const V s=sun(),d=s.y>0.f?s:-s;
    Layer c=cloudLayer(s);
    c.low=0.f;
    c.origin=vec((id.x+.5f)/tile.width,c.origin.y,(id.y+.5f)/tile.width);
    const int perLayer=cloud::budget(params.sky.detailed,params.sky.moon,params.camera[C_SUN+1]).steps;
    const float dl=1.f/(c.inv*tile.layers*perLayer*fmaxf(.001f,d.y));
    float tau=0.f;
    for(int l=tile.layers-1;l>=0;--l) {
        for(int i=perLayer-1;i>=0 && tau<36.f;--i) {
            const V p=d*((l*perLayer+i+.5f)*dl);
            tau+=density<false>(c,p)*c.extinction*dl;
        }
        tile.samples[(l*tile.width+id.y)*tile.width+id.x]=expf(-tau);
    }
}
SG V keyFlux(V s) {
    const bool day=s.y>0.f;
    const float rain=rainLevel();
    if (day) {
        const float k=sat(params.camera[C_DAYLIGHT]/fmaxf(.14f,1.f-.86f*rain));
        return color3(params.sky.columns[KEY])*(k*(1.f-.86f*rain));
    }
    if(params.sky.moon.values)
        return params.sky.moon.phase==4?gray(0.f):color3(params.sky.columns[MOON])*params.camera[C_MOON];
    return vec(.70f,.82f,1.10f)*(.022f*params.camera[C_MOON]);
}
SG V editedKey(V s) {
    V key=keyFlux(s);
    if (graphics::active(params.shaders,graphics::Key)) {
        graphics::Inputs in{};
        in.dir=s.y>0.f?s:-s;
        in.value=key;
        key=graphics::bound(graphics::evaluate(params.shaders,graphics::Key,in),0.f,1.e4f);
    }
    return key;
}
extern "C" __global__ void __raygen__weatherMap() {
    const auto id=optixGetLaunchIndex();
    const auto& sky=params.sky;
    const int w=sky.width,h=sky.height;
    const bool detail=params.width>0;
    V d;
    float edge=0.f;
    LatLong coarse{};
    if(detail) {
        const float x=(id.x+.5f)*(2.f/sky.patch.width)-1.f,y=(id.y+.5f)*(2.f/sky.patch.height)-1.f;
        d=patchRay(sky.patch,x,y);
        edge=patchBorder(sky.patch,x,y);
        // Only sample the already finished spherical pass, never the
        // patch we are currently writing.
        if(edge>0.f) coarse=latLongUV(d,w,h,0.f);
    } else {
        const float u=(id.x+.5f)*(2.f*PI/w),v=(id.y+.5f)*(PI/h);
        float sp,cp,st,ct;
        sincosf(u,&sp,&cp); sincosf(v,&st,&ct);
        d=vec(cp*st,ct,sp*st);
    }
    const V s=sun();
    V air=gray(0.f);
    if (s.y>-.153f || moonlit()) air=airRadiance(d,s);
    const float night=smooth01((.055f-s.y)*7.5f);
    if (night>0.f) air=air+darkRadiance(d,s)*night;
    air=air+vec(.64f,.76f,1.f)*((luminousStroke()?.024f:.72f)*flash());
    const auto& drops=params.sky.drops;
    const Layer layer=cloudLayer(s,false,drops.amplitude!=nullptr);
    if(!detail && !(id.x|id.y)) sky.map[w*h]=four(editedKey(s),1.f);
    CloudFactors daylight;
    float parallax;
    const F4 clouds=transfer(layer,d,4200.f,&daylight,&parallax);
    if(!detail && sky.cloudParallax)
        sky.cloudParallax[id.y*w+id.x]=parallax>0.f?parallax:0.f;
    V base=color3(clouds)+air*clouds.w;
    float degrees=0.f;
    const float amount=rainbow::weight(d,s,degrees);
    if(amount>0.f) base=base+editedKey(s)*rainbow::rgb(params.sky.rain,rainbow::angle(degrees))*amount;
    // Keep the scattering weight for spectral transport. An arbitrary
    // RGB sky stage sees the complete sky and owns its final colour.
    const int slot=id.y*(detail?sky.patch.width:w)+id.x;
    const int i=detail?patchStart(sky)+slot:slot;
    const auto& field=sky.daylight;
    if(field.weights && (detail || (i>=field.first && i<field.end))) {
        CloudLight value{daylight.beam,daylight.sky};
        if(edge>0.f) {
            const auto old=cloudLookup(field,coarse);
            value={mix1(value.beam,old.beam,edge),mix1(value.sky,old.sky,edge)};
        }
        field.weights[(detail?field.end:0)+slot-field.first]=value;
    }
    if(drops.amplitude && (detail || (i>=drops.first && i<drops.end))) {
        const float a=daylight.single;
        drops.amplitude[(detail?drops.end:0)+slot-drops.first]=
            edge>0.f?mix1(a,cloudDrops::strength(drops,coarse),edge):a;
    }
    if(float* t=sky.airTransmission) {
        if(!detail && slot<1+STROKE_SAMPLES) t[w*h+slot]=0.f;
        float a=clouds.w;
        if(edge>0.f) a=mix1(a,latLongScalar(coarse,t[coarse.a],t[coarse.b],t[coarse.c],t[coarse.d]),edge);
        t[i]=a;
    }
    F4 pixel=four(base,params.sky.rain.table?amount:clouds.w);
    if (graphics::active(params.shaders,graphics::Sky)) {
        graphics::Inputs in{};
        in.dir=d;
        in.value=color3(pixel);
        pixel=four(graphics::bound(graphics::evaluate(params.shaders,graphics::Sky,in),0.f,1.e4f),0.f);
    }
    // A separate celestial layer leaves the sky, key and finite air
    // transport intact. It sits behind cloud extinction even with a
    // custom RGB sky. Never bake spectral energy into that RGB residual.
    const bool banded=params.sky.glow!=nullptr;
    const bool layerActive=graphics::active(params.shaders,graphics::Airglow);
    V weight=gray(0.f);
    const bool upper=detail?d.y>0.f:id.y<unsigned(h/2);
    if(upper && (banded || layerActive)) {
        weight=gray(1.f);
        if(layerActive) {
            graphics::Inputs in{};
            in.dir=d;
            weight=graphics::bound(graphics::evaluate(params.shaders,graphics::Airglow,in),0.f,1.e4f);
        }
        weight=weight*clouds.w;
        if(!banded) pixel=four(color3(pixel)+weight,pixel.w);
    }
    if(banded && (detail || upper)) {
        if(edge>0.f) weight=mix3(weight,airglow::weights(sky,coarse),edge);
        sky.glow[GLOW_HEADER+(detail?w*(h/2):0)+slot]={weight.x,weight.y,weight.z};
    }
    if(edge>0.f) {
        const V rgb=mix3(color3(pixel),latLongColour(coarse,sky.map),edge);
        pixel=four(rgb,mix1(pixel.w,latLongWeight(coarse,sky.map),edge));
    }
    sky.map[i]=pixel;
}
} // namespace atmosphere
