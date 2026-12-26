#pragma once
#include "film.cuh"
#include "../meter.cuh"
#include "raster.h"
#include "composite_depth.cuh"
// Vanilla fades in display space. Inverting its sky colour BEFORE the blend
// turns a near-white blue channel into several stops of spurious blue light.
// Invert the mixed colour instead, retaining over-range energy for bloom.
SG float foggedLight(float x,float fog,float t) {
    const float c=sat(filmEncode(x)*(1.f-t)+fog*t);
    const float y=srgbToLinear(c);
    const float a=2.43f*y-2.51f, b=.59f*y-.03f;
    return (-b-sqrtf(b*b-.56f*a*y))/(2.f*a)+(1.f-t)*fmaxf(0.f,x-7.24166f);
}
// Display-only approximation to diffusion in a cluster of thin leaves. Share
// a little light over roughly one leaf, not across gaps, sky or distant trees.
// The walk, shadows, material guides and cutout coverage stay independent.
SG V canopyLight(int x,int y,float depth,V lit,float exposure) {
    const float footprint=depth*(2.f*params.camera[12]/params.height);
    const int step=int(clampf(.075f/fmaxf(footprint,.001f)+.5f,1.f,5.f));
    V sum=gray(0.f);
    float weights=0.f;
    for(int k=0;k<4;++k) {
        const int sx=x+(k==0?-step:k==1?step:0), sy=y+(k==2?-step:k==3?step:0);
        if(unsigned(sx)>=unsigned(params.width) || unsigned(sy)>=unsigned(params.height)) continue;
        const int j=sy*params.width+sx;
        const PixelInfo& other=params.pixelInfo[j];
        if(other.displayKind!=DISPLAY_LEAF) continue;
        const float w=sat(1.f-fabsf(other.guideBase-depth)*.6f);
        const V c=finite3(color3(params.accum[j]));
        const float safe=w/(1.f+exposure*luminance(c));
        sum=sum+c*safe;
        weights+=safe;
    }
    return lit+(sum-lit*weights)*(.28f/fmaxf(2.f,weights));
}
// Finish pass: the summed radiance becomes the DLSS colour input, or the classic resolve inputs with the
// first surface's diffuse illumination demodulated (stored divided by its albedo; channels with almost
// no diffuse albedo stay in the remainder, as do emission, reflections and views through glass/water).
extern "C" __global__ void __raygen__finish() {
    const uint3 id=optixGetLaunchIndex();
    const int at=id.y*params.width+id.x;
    const PixelInfo info=params.pixelInfo[at];
    V result=finite3(color3(params.accum[at]));
    // Tint by the cosine mean of clear skylight. The directional dome
    // includes cloud banks kilometres behind the hit. The actual cloud
    // between the eye and the surface is integrated once below.
    float veil=0.f;
    if(info.guideBase>8.f && atmosphericLook() && params.fog.aerial>0.f) {
        veil=lookVeil(info.guideBase);
        const V ambient=atmosphere::nonnegative(atmosphere::diffuseSky())*
                        (atmosphere::diffuseAir(sun())/PI);
        result=mix3(result,ambient,veil);
    }
    // A finite surface is behind only the portion of the cloud before its
    // first intersection. A cloud on the sky dome alone vanished over terrain.
    float pathT=1.f;
    if((params.sky.cloud || params.sky.rain.table || atmosphere::luminousStroke()) && info.guideBase>0.f) {
        const V d=rayDirection(params.camera,id.x+.5f,id.y+.5f);
        if (atmosphere::intersects(d,info.guideBase)) {
            const F4 layer=atmosphere::segment(d,info.guideBase);
            result=color3(layer)+result*layer.w;
            pathT=layer.w;
        }
    }
    V airT=gray(1.f);
    if(info.guideBase>0.f && params.camera[C_FOG]<=0.f && atmosphere::localAir() && !(params.flags&SPECTRAL_WALK)) {
        const V d=rayDirection(params.camera,id.x+.5f,id.y+.5f);
        const auto air=atmosphere::aerialRgb(d,info.guideBase,pathT);
        result=air.light+result*air.through;
        airT=air.through;
    }
    const bool extent=params.fog.invRange<=0.f && landscape::captured();
    const bool skyFog=info.fog>0.f && (extent || (customSky() && params.fog.alpha>=.999f));
    // Use the direction of the *physical* primary ray, never the virtual DLSS reflection depth.
    // Mix in scene-linear light. This also keeps the sky behind a tree and a fully fogged tree identical.
    if (skyFog) {
        const V d=rayDirection(params.camera,id.x+.5f,id.y+.5f);
        result=mix3(result,extent?landscape::environment(d):skyRadiance(d),info.fog);
    }
    if(params.dlssOn) {
        const float exposure=currentExposure(), k=params.dlssPreExposure>0.f?params.dlssPreExposure:1.f;
        float limit=64.f/exposure;
        // At high gain a single legitimate sample of a nearby lantern
        // can exceed the display guard by several stops. Keep headroom
        // on ordinary surfaces only, out of the sky and reflection guides.
        if((params.flags&SPECTRAL_WALK) && !(params.flags&REFERENCE) &&
           info.guideBase>0.f && info.displayKind==0)
            limit=fmaxf(limit,fminf(256.f/exposure,4.f));
        V lit=reconstructionInput(result,limit);
        if(info.displayKind==DISPLAY_LEAF) lit=canopyLight(int(id.x),int(id.y),info.guideBase,lit,exposure);
        V c=lit*k;
        if(info.fog>0.f && !skyFog) {
            const V f=read3(params.fog.rgb), d=lit*exposure;
            c=vec(foggedLight(d.x,f.x,info.fog),foggedLight(d.y,f.y,info.fog),
                  foggedLight(d.z,f.z,info.fog))*(k/exposure);
        }
        c=reconstruction::encode(reconstruction::space(params.flags,params.shaders.mask),c);
        surf2Dwrite(make_float4(c.x,c.y,c.z,info.coverage),
                    params.dlssSurface[0],int(id.x)*16,params.height-1-int(id.y));
        return;
    }
    V other=result, lighting=gray(0.f), albedo=gray(0.f);
    F4 dd=params.accumDiffuse[at];
    dd=four(color3(dd)*airT*(pathT*(1.f-veil)),dd.w);
    if (skyFog) {
        dd=four(color3(dd)*(1.f-info.fog),dd.w);
        params.pixelInfo[at].fog=0.f;  // already applied here, not again in the display pass
    }
    if(dd.w>0.f) {
        const V a=color3(params.reflectance[at]), d=color3(dd);
        const V mask=vec(a.x>=.02f?1.f:0.f,a.y>=.02f?1.f:0.f,a.z>=.02f?1.f:0.f);
        albedo=a*mask;
        other=other-d*mask;
        lighting=vec(mask.x>0.f?d.x/a.x:0.f,mask.y>0.f?d.y/a.y:0.f,mask.z>0.f?d.z/a.z:0.f);
    }
    params.sample[at]=four(other,info.coverage);
    params.lighting[at]=four(lighting,dd.w);
    params.reflectance[at]=four(albedo,0.f);
}

// ------------------------------------------------------------- Exposure and output
SG float exposureValue() { return currentExposure(); }
// Display pixel (x,y) of an ow x oh output: the nearest first-hit depth around the render pixel it
// shows (3x3), so jittered and upscaled silhouettes never fall behind vanilla's copy of the same edge.
SG void writeOutputDepth(int at,unsigned x,unsigned y,int ow,int oh) {
    if(!params.outputDepth || !params.compositeDepth) return;
    params.outputDepth[at]=raster::outputDepth(x,y,ow,oh,params.width,params.height,
                                                params.compositeDepth,params.pixelInfo,customSky());
}
// Reference / raw frames and the OptiX display fallback have no
// bloom or night pass. Their neighbouring inputs are still immutable:
// for raw stencils a second launch follows the completed resolve.
struct ResolvePixels {
    bool plate;
    __device__ V operator()(int x,int y) const {
        if(plate) return skyRadiance(rayDirectionSized(params.camera,x+.5f,y+.5f,PLATE_W,PLATE_H))*exposureValue();
        V c;
        int i;
        if(params.dlssOutput) {
            const float4 v=tex2D<float4>(params.dlssOutput,x+.5f,params.outHeight-y-.5f);
            const auto space=reconstruction::space(params.flags,params.shaders.mask);
            c=reconstruction::decode(space,vec(v.x,v.y,v.z))*(params.dlssPreExposure>0.f?1.f/params.dlssPreExposure:1.f);
            i=y*params.outWidth+x;
        } else {
            i=y*params.width+x;
            c=color3((params.flags&DENOISE)?params.denoised[i]:params.resolved[i]);
        }
        if(params.rain.pixels) {
            const F4 a=developedParticle(params.rain.pixels+i);
            c=c*(1.f-a.w)+color3(a);
        }
        return c*exposureValue();
    }
};
// Filmic shoulder with a neutral white point and sRGB; premultiplied alpha (the composite blends ONE,
// ONE_MINUS_SRC_ALPHA). Fallback of post.cu's display (no light look here).
SG unsigned displayColor(V c,float alpha,int at=-1) {
    if(at>=0 && params.rain.pixels) {
        const F4 a=developedParticle(params.rain.pixels+at);
        c=c*(1.f-a.w)+color3(a);
    }
    const bool perceptual=(unsigned(params.camera[C_FEATURES])&PERCEPTUAL_DISPLAY)!=0;
    V d=c*exposureValue();
    if(graphics::active(params.shaders,graphics::Post)) {
        const int w=at<0?PLATE_W:params.dlssOn?params.outWidth:params.width;
        const int h=at<0?PLATE_H:params.dlssOn?params.outHeight:params.height;
        const auto id=optixGetLaunchIndex();
        d=graphics::grade(params.shaders,graphics::postView(params.camera),d,id.x,id.y,w,h,
                          ResolvePixels{at<0},perceptual,at<0?nullptr:params.waterPath);
    }
    d=film::encode(d,sat(params.camera[C_ROLLOFF]),perceptual);
    const float a=sat(alpha);
    return __float2uint_rn(a*255.f)<<24 | __float2uint_rn(d.z*a*255.f)<<16 |
           __float2uint_rn(d.y*a*255.f)<<8 | __float2uint_rn(d.x*a*255.f);
}
// Sample finite cloud segments from their actual entry, not the eye.
// Each direction stores the cumulative transfer at nine distances.
// Matching entry and exit analytically in the compositor prevents
// bilinear filtering from bringing clouds across a nearer ridge.
SG void cloudSlice(unsigned x,unsigned y) {
    const int layer=(y/raster::height)*raster::tiles+x/raster::width;
    const V d=rayDirectionSized(params.camera,x%raster::width+.5f,y%raster::height+.5f,
                                 raster::width,raster::height);
    const float limit=fminf(2048.f,fmaxf(384.f,1.6f*params.camera[C_HORIZON]));
    F4 v={0.f,0.f,0.f,1.f};
    if(atmosphere::intersects(d,limit) && params.sky.cloud) {
        const auto c=atmosphere::cloudLayer(sun());
        float first,last;
        if(atmosphere::cloudSpan(c,d,first,last) && first<limit) {
            const float t=first+(fminf(last,limit)-first)*((layer+1.f)/raster::layers);
            v=atmosphere::transfer(c,d,t);
        }
    }
    auto* out=reinterpret_cast<ushort4*>(params.skyPlate+PLATE_W*PLATE_H);
    const float e=exposureValue();
    using raster::halfValue;
    out[y*PLATE_W+x]=make_ushort4(halfValue(v.x*e),halfValue(v.y*e),halfValue(v.z*e),halfValue(v.w));
}
// The raster far field must converge towards the traced sky, not the biome fog colour.
// This small, bottom-up plate follows colour and depth in the shared PBO. No host round trip.
extern "C" __global__ void __raygen__skyPlate() {
    const uint3 id=optixGetLaunchIndex();
    if(id.y>=PLATE_H) { cloudSlice(id.x,id.y-PLATE_H); return; }
    const V d=rayDirectionSized(params.camera,id.x+.5f,id.y+.5f,PLATE_W,PLATE_H);
    const V c=skyRadiance(d);
    params.skyPlate[id.y*PLATE_W+id.x]=displayColor(c,1.f);
}
// Center-weighted log-luminance histogram over a sparse 1/16 pixel subset of a width x height image.
SG void meter(uint3 id,V c,int width,int height) {
    if(!params.histogram || (id.x&3u) || (id.y&3u)) return;
    const float Y=luminance(c);
    float cx=(id.x+.5f)/width-.5f, cy=(id.y+.5f)/height-.5f;
    atomicAdd(params.histogram+exposureBin(log2f(fmaxf(Y,1e-12f))),cx*cx+cy*cy<.09f?3u:1u);
}
// The classic denoiser copies the centre ray's binary sky mask. At an upscaled
// silhouette measure coverage instead: eight fixed visibility rays, no shading
// or history. Keep the centre sample and its depth for motion and metering.
SG void silhouetteCoverage(uint3 id,int at) {
    if(customSky() || params.camera[C_UNDERWATER]>.5f) return;
    const bool sky=params.compositeDepth[at]>=raster::skyThreshold;
    bool edge=false;
    for(int y=-1;y<=1;++y) for(int x=-1;x<=1;++x) {
        const int i=int(id.x)+x, j=int(id.y)+y;
        if(unsigned(i)<unsigned(params.width) && unsigned(j)<unsigned(params.height))
            edge|=(params.compositeDepth[j*params.width+i]>=raster::skyThreshold)!=sky;
    }
    if(!edge) return;
    const float radius=params.camera[C_RADIUS]>0.f?params.camera[C_RADIUS]:FAR_RAY;
    int hits=sky?0:1;
    #pragma unroll 1
    for(int i=0;i<8;++i) {
        // A rotated grid with a different x and y in each stratum.
        const float x=(i+.5f)*.125f, y=(((3*i+1)&7)+.5f)*.125f;
        const V dir=rayDirection(params.camera,id.x+x,id.y+y);
        hits+=trace(cameraOrigin(),dir,primaryLimit(dir,radius),OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT,
                    VIS_PRIMARY|VIS_LOOK).t>=0.f;
    }
    params.pixelInfo[at].coverage=(sky?1.f:params.albedo[at].w)*(hits*(1.f/9.f));
}
extern "C" __global__ void __raygen__resolve() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    F4 current=params.sample[at], guide=params.guide[at], lit=params.lighting[at];
    V c=finite3(color3(current)), albedo=color3(params.reflectance[at]), lc=finite3(color3(lit));
    bool demodulated=lit.w>0.f;
    if(params.meterOnly) {
        // DLSS does the temporal work (and exposure is metered on its output): readLinear sees
        // this frame's raw radiance.
        params.resolved[at]=four(c+albedo*lc,1.f);
        return;
    }
    if(params.flags&REFERENCE) {
        // Progressive reference: running mean of independent jittered frames while camera,
        // scene and resolution stay unchanged. No spatial filter, no cap, no denoiser.
        V total=c+albedo*lc;
        F4 hist=params.prevHistory[at];
        bool keep=params.staticFrames>0 && params.historyValid && hist.w>0.f &&
                  params.prevWidth==params.width && params.prevHeight==params.height;
        float count=keep?hist.w+1.f:1.f;
        V mean=keep?mix3(color3(hist),total,1.f/count):total;
        meter(id,mean,params.width,params.height);
        params.history[at]=four(mean,count);
        params.lightingHistory[at]={0,0,0,0};
        params.resolved[at]=four(mean,count);
        if(!(params.shaders.mask&graphics::PostReads)) params.output[at]=displayColor(mean,current.w,at);
        writeOutputDepth(at,id.x,id.y,params.width,params.height);
        return;
    }
    // Real time: radiance that carries texture detail (albedo, emission, reflections, views
    // through glass) keeps only a short history. The first surface's diffuse illumination,
    // which is smooth, gets a long motion-compensated history and is multiplied by THIS
    // frame's albedo, so moving textures are never blurred by repeated resampling.
    V other=c, light=lc;
    float countO=1.f, countL=1.f;
    F4 mv=params.motion[at];
    // A deterministic dome already measures this direction. Reusing its old lighting smears
    // moving weather and makes an identical frozen frame change after an environment switch.
    if(params.historyValid && mv.w>0.f && !(params.sky.map && guide.w<=0.f)) {
        bool sky=guide.w<=0.f;
        V n=color3(guide);
        float n2=dot3(n,n);
        V nUnit=n*rsqrtf(fmaxf(n2,1e-12f));
        V prevEye=read3(params.previous);
        V world=cameraOrigin()+rayDirection(params.camera,id.x+.5f,id.y+.5f)*guide.w;
        V rel=world-prevEye;
        float predicted=sqrtf(dot3(rel,rel));
        float fx=mv.x-.5f, fy=mv.y-.5f;
        int x0=__float2int_rd(fx), y0=__float2int_rd(fy);
        float ax=fx-x0, ay=fy-y0, wO=0.f, nO=0.f, wL=0.f, nL=0.f;
        V sumO=gray(0.f), sumL=gray(0.f);
        for(int k=0;k<4;++k) {
            int x=x0+(k&1), y=y0+(k>>1);
            float w=((k&1)?ax:1.f-ax)*((k>>1)?ay:1.f-ay);
            if(w<=1e-4f || unsigned(x)>=unsigned(params.prevWidth) || unsigned(y)>=unsigned(params.prevHeight)) continue;
            int prev=y*params.prevWidth+x;
            F4 g=params.prevGuide[prev];
            bool ok;
            if(sky) ok=g.w<=0.f;
            else {
                // Same surface: the previous sample lies on this pixel's tangent plane (robust
                // at grazing angles) and has the same normal and material class.
                V previousPoint=prevEye+rayDirectionSized(params.previous,x+.5f,y+.5f,params.prevWidth,params.prevHeight)*g.w;
                ok=g.w>0.f && fabsf(dot3(previousPoint-world,nUnit))<.02f+.003f*predicted &&
                   fabsf(dot3(n,color3(g))-n2)<.07f;
            }
            if(!ok) continue;
            F4 ho=params.prevHistory[prev];
            if(ho.w>0.f) { sumO=sumO+color3(ho)*w; wO+=w; nO+=ho.w*w; }
            if(demodulated) {
                F4 hl=params.prevLightingHistory[prev];
                if(hl.w>0.f) { sumL=sumL+color3(hl)*w; wL+=w; nL+=hl.w*w; }
            }
        }
        bool still=params.staticFrames>0;
        bool animated=params.camera[C_TIME]!=params.previous[C_TIME];
        bool movingWater=animated && n2>3.f;
        float gloss=mv.z;
        float capO=movingWater?5.f:still?64.f:n2>3.f?8.f:n2>1.8f?6.f:6.f-2.f*gloss*gloss;
        float capL=still?64.f:32.f;
        if(animated && lit.w>1.5f) capL=fminf(capL,8.f);   // moving caustics on this surface
        capO=fminf(capO,params.historyCap);
        capL=fminf(capL,params.historyCap);
        if(wO>.05f) { countO=fminf(nO/wO+1.f,capO); other=mix3(sumO*(1.f/wO),c,1.f/countO); }
        if(wL>.05f) { countL=fminf(nL/wL+1.f,capL); light=mix3(sumL*(1.f/wL),lc,1.f/countL); }
    }
    V combined=other+albedo*light;
    // Denoised frames are metered once, in display. Adding reflected light here too
    // gave sky pixels a vote and mixed two incompatible histograms on the OptiX path.
    if(!(params.flags&DENOISE)) meter(id,combined,params.width,params.height);
    // Diagnostics: mean temporal history length over the metered pixels.
    if(params.histogram && !(id.x&3u) && !(id.y&3u)) {
        atomicAdd(params.histogram+EXPOSURE_BINS,unsigned(demodulated?countL:countO));
        atomicAdd(params.histogram+EXPOSURE_BINS+1,1u);
    }
    // A small moving droplet can cover a pixel for one frame. Keep
    // the accumulated background for a static view and show only the
    // current droplet. Reprojection still tests the previous surface.
    if(params.pixelInfo[at].displayKind==DISPLAY_SPRAY && params.staticFrames>0 && params.historyValid &&
       params.camera[C_TIME]!=params.previous[C_TIME] && params.prevWidth==params.width && params.prevHeight==params.height) {
        params.guide[at]=params.prevGuide[at];
        params.history[at]=params.prevHistory[at];
        params.lightingHistory[at]=params.prevLightingHistory[at];
    } else {
        params.history[at]=four(other,countO);
        params.lightingHistory[at]=four(light,demodulated?countL:0.f);
    }
    // The OptiX denoiser works in half precision: radiance far above display white (the
    // sun disc is ~6.6e4, its glints and refractions too) overflows it into flat blocks.
    // Clamp only its input, at 64x the current white point; history stays unclamped.
    V shown=combined;
    if(params.flags&DENOISE) {
        float limit=64.f/currentExposure();
        shown=reconstructionInput(shown,limit);
    }
    params.resolved[at]=four(shown,countO);
    if(!(params.flags&DENOISE)) {
        if(!(params.shaders.mask&graphics::PostReads)) params.output[at]=displayColor(combined,current.w,at);
        writeOutputDepth(at,id.x,id.y,params.width,params.height);
    }
    else silhouetteCoverage(id,at);
}
// The OptiX fallback meters reflected radiance, with a separate grey point.
extern "C" __global__ void __raygen__exposure() {
    updateMeter(params.histogram,params.exposure,params.camera[C_EV],.30f,params.meterMs);
}
extern "C" __global__ void __raygen__display() {
    uint3 id=optixGetLaunchIndex();
    if(params.dlssOutput) {
        // Display-size DLSS result; DLSS upscales the vanilla-blend alpha together with the colour.
        int at=id.y*params.outWidth+id.x;
        float4 c=tex2D<float4>(params.dlssOutput,id.x+.5f,params.outHeight-id.y-.5f);   // NGX rows: top down
        const float k=params.dlssPreExposure>0.f?1.f/params.dlssPreExposure:1.f;          // pre-exposed output
        const auto space=reconstruction::space(params.flags,params.shaders.mask);
        const V rgb=reconstruction::decode(space,vec(c.x,c.y,c.z))*k;
        // Exposure follows the reconstructed image: the log-average of noisy input samples drops
        // with their noise, so metering the input would change exposure with the noise level.
        meter(id,rgb,params.outWidth,params.outHeight);
        params.output[at]=displayColor(rgb,sat(c.w),at);
        writeOutputDepth(at,id.x,id.y,params.outWidth,params.outHeight);
        return;
    }
    int at=id.y*params.width+id.x;
    if(!(params.flags&DENOISE)) {
        // The original pass already metered this frame and wrote depth.
        params.output[at]=displayColor(color3(params.resolved[at]),params.sample[at].w,at);
        return;
    }
    meter(id,color3(params.denoised[at]),params.width,params.height);
    params.output[at]=displayColor(color3(params.denoised[at]),params.albedo[at].w,at);
    writeOutputDepth(at,id.x,id.y,params.width,params.height);
}
