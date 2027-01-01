// Display and exposure as plain CUDA kernels (no OptiX launch and stack): tone mapping of the DLSS output
// or the denoised image, centre-weighted metering, the light look (bloom of strong light, night look of weak light;
// optics.cuh) and the first-hit depth plane for the depth-tested composite. The OptiX raygen versions in pathtrace.cu
// remain as a fallback (no bloom there).
#include "film.cuh"
#include "display.h"
#include "meter.cuh"
#include "graphics_eval.cuh"
#include "shutter.cuh"
#include "live/water_motion.cuh"
#include "live/backdrop.cuh"
#include "live/composite_depth.cuh"
#include "live/raster.h"
#include "live/landscape.cuh"

// Each output address has a unique owner. Apply the directly visible
// radiance in the linear RGB output before bloom, metering and grading.
// No temporal reconstruction, display clamp or second exposure here.
extern "C" __global__ void displayLamps(lampImage::Layer layer,unsigned long long surface,
                                        int width,int height,float gain) {
    const unsigned i=blockIdx.x*blockDim.x+threadIdx.x;
    if(i>layer.mask) return;
    const auto cell=layer.cells[i];
    if(!cell.address) return;
    const int at=int(cell.address-1),x=at%width,y=height-1-at/width;
    float4 v=surf2Dread<float4>(surface,x*16,y);
    const float k=gain>0.f?gain:1.f;
    v.x+=k*cell.r; v.y+=k*cell.g; v.z+=k*cell.b;
    surf2Dwrite(v,surface,x*16,y);
}

__device__ V finitePost(V v) {
    auto f=[](float x) { return (__float_as_uint(x)&0x7f800000u)!=0x7f800000u?x:0.f; };
    return vec(f(v.x),f(v.y),f(v.z));
}

// Illumination metering (an incident-light meter): the histogram gets the luminance a grey card (METER_GREY) would have
// under each pixel's light, i.e. the pixel's luminance over its albedo. Metering reflected luminance let dark textures
// set the exposure: a view centred on dark green leaves at noon was exposed 3x brighter than the open view next to it,
// which blew the sunlit ground out to white while the leaves stayed dark. A miss behind
// a window is still sky, even when RR needs the normal and reflectance of the pane.
constexpr float METER_GREY=.18f, METER_ALBEDO_MIN=.03f;
__device__ float meterAlbedo(const DisplayArgs& a,int x,int y) {
    if(a.reflected) return METER_GREY;
    const int rx=min(a.width-1,int((x+.5f)*a.width/float(a.outW))), ry=min(a.height-1,int((y+.5f)*a.height/float(a.outH)));
    const int at=ry*a.width+rx;
    if(a.atmosphere && ((a.compositeDepth && a.compositeDepth[at]>=raster::skyThreshold) ||
                        (a.pixels && a.pixels[at].displayKind==DISPLAY_OPTICAL_SKY))) {
        // A small sky vote keeps exposure responsive above the clouds even without a single
        // incident-light guide. Give the ground most of the influence in ordinary views.
        return ((x+3*y)&31)==0?.42f:0.f;
    }
    if(a.diffuseTex) {
        // Fog is a display colour divided by exposure, not illumination on the object.
        if(a.pixels[ry*a.width+rx].fog>.05f) return 0.f;
        const float4 d=tex2D<float4>(a.diffuseTex,rx+.5f,a.height-ry-.5f);
        const float4 s=a.specularTex?tex2D<float4>(a.specularTex,rx+.5f,a.height-ry-.5f):make_float4(0.f,0.f,0.f,0.f);
        return luminance(reconstruction::decode(a.colorSpace,vec(d.x+s.x,d.y+s.y,d.z+s.z)));
    }
    if(a.albedo && a.outW==a.width && a.outH==a.height) return luminance(color3(a.albedo[y*a.outW+x]));
    return METER_GREY;   // no guide: reflected-light metering
}

__device__ float exposureOf(const DisplayArgs& a) {
    if(a.manual>0.f) return a.manual;
    const float e=a.exposureState?a.exposureState[0]:0.f;
    return e>0.f?e:.83f;
}
__device__ V developNight(const DisplayArgs& a,V c,float night) {
    const float e=exposureOf(a);
    return lookNight(c*e,night,a.look.foot,a.look.adapt?e:0.f);
}
__device__ V sourceColor(const DisplayArgs& a,int x,int y,float& alpha) {
    if(a.dlssTex) {
        const float4 v=tex2D<float4>(a.dlssTex,x+.5f,a.outH-y-.5f);    // NGX rows: top down
        alpha=sat(v.w);
        const V rgb=reconstruction::decode(a.colorSpace,vec(v.x,v.y,v.z));
        return finitePost(rgb*(a.dlssScale>0.f?1.f/a.dlssScale:1.f));
    }
    const int at=y*a.outW+x;
    alpha=a.albedo[at].w;
    return finitePost(color3(a.denoised[at]));
}
// Only an existing bright, directly visible sky sample is eligible. Recover
// the gain removed by reconstructionInput from the same terrain, cloud
// transmission and subpixel aperture as backdrop::disc. A ratio, never an
// additive replacement: dark limbs and foreground silhouettes stay dark.
static __device__ __noinline__ V lunarPixel(const DisplayArgs& a,int x,int y,V c,bool glow) {
    const auto& m=a.moon;
    const int rx=min(a.width-1,int((x+.5f)*a.width/float(a.outW)));
    const int ry=min(a.height-1,int((y+.5f)*a.height/float(a.outH)));
    const float e=exposureOf(a);
    if(!(luminance(c)*e>.065f && e*m.region.reference>m.region.target)) return c;
    const V d=rayDirectionSized(m.camera,x+.5f,y+.5f,a.outW,a.outH);
    const float mask=lunar::weight(m.region,d);
    if(!(mask>0.f)) return c;
    // The depth plane is point sampled. RR pixels on a silhouette can
    // still contain a very bright fraction of the sky next to that point.
    // Only admit such edges when the signal has the colour of the beam.
    if(a.compositeDepth[ry*a.width+rx]<raster::skyThreshold) {
        const V key=color3(*m.key);
        if(!(maximum(c)*e>1.f && maximum(key)>0.f)) return c;
        const V diff=c*(1.f/maximum(c))-key*(1.f/maximum(key));
        if(dot3(diff,diff)>.025f) return c;
        bool edge=false;
        for(int j=max(0,ry-1);j<=min(a.height-1,ry+1);++j)
            for(int i=max(0,rx-1);i<=min(a.width-1,rx+1);++i)
                if(a.compositeDepth[j*a.width+i]>=raster::skyThreshold) edge=true;
        if(!edge) return c;
    }
    // Outside the beam and the reconstruction filter there is no
    // clipped disc signal to recover. Only the smooth toe applies.
    if(mask<1.f)
        return lunar::bracket(m.region,c,e,a.rolloff,1.f,glow,mask);
    const float om=lunar::aperture(m.disc.axis.w);
    const float footprint=m.camera[12]*(1.f/a.outH+m.camera[13]/a.outW);
    const auto sample=backdrop::moonBeam(m.shadow,read3(m.camera),d,footprint);
    const float peak=maximum(color3(*m.key))*e/(2.f*PI*om);
    // A resolved topographic texel needs the same single sample as
    // the backdrop. Avoid 36 redundant probes at high magnification.
    const float r=m.region.radius;
    const V delta=d-m.region.axis;
    if(r>MOON_SIDE*footprint && !sample.resample &&
       dot3(delta,delta)<(r-footprint)*(r-footprint)) {
        const float b=peak*sample.eval(m.shadow,m.disc,d);
        const float recovery=b/fmaxf(64.f,maximum(c)*e);
        return lunar::bracket(m.region,c,e,a.rolloff,fmaxf(1.f,recovery),glow,mask);
    }
    float original=0.f,limited=0.f;
    constexpr int side=6;
    #pragma unroll 1
    for(int i=0;i<side*side;++i) {
        const V ray=rayDirectionSized(m.camera,x+(i%side+.5f)/side,y+(i/side+.5f)/side,a.outW,a.outH);
        if(!lunar::occulted(m.disc,ray)) continue;
        const float b=peak*sample.eval(m.shadow,m.disc,ray);
        original+=b;
        limited+=fminf(b,64.f);
    }
    // A neighbouring pixel can contain only a lit cloud. Its smooth
    // exposure must continue all the way to the illuminated limb.
    const float recovered=original/fmaxf(limited,maximum(c)*e*(side*side));
    return lunar::bracket(m.region,c,e,a.rolloff,fmaxf(1.f,recovered),glow,mask);
}
// Develop the measured water highlight separately from the light on
// its neighbours. The walk stores the visible part of the lunar beam
// in the otherwise unused fourth component of the RGB sum. It never
// enters the linear image, light meter, RR or denoising guides.
static __device__ __noinline__ V lunarGlint(const DisplayArgs& a,int x,int y,V c,bool glow) {
    const auto& m=a.moon;
    const float exposure=exposureOf(a);
    if(!(luminance(c)*exposure>.065f && exposure*m.reflected.reference>m.reflected.target)) return c;
    const float fx=(x+.5f)*a.width/float(a.outW)-.5f,fy=(y+.5f)*a.height/float(a.outH)-.5f;
    const int ix=int(floorf(fx)),iy=int(floorf(fy));
    const float u=fx-ix,v=fy-iy;
    // A guide fraction, never the noisy radiance itself. Reuse the colour
    // already reconstructed by the display path. Keep foreground lights
    // separate, even in pixels where the pool also receives a lamp.
    float glint=0.f,all=0.f;
    #pragma unroll
    for(int i=0;i<4;++i) {
        const int rx=max(0,min(a.width-1,ix+(i&1))),ry=max(0,min(a.height-1,iy+(i>>1)));
        const F4 s=m.returns[ry*a.width+rx];
        const float w=(i&1?u:1.f-u)*(i&2?v:1.f-v);
        glint+=w*s.w;
        all+=w*luminance(color3(s));
    }
    if(!(glint>0.f && all>0.f)) return c;
    return lunar::reflection(m.reflected,c,exposure,a.rolloff,glint/all,glow);
}
// Pyramid levels are float4 (16-byte loads; w unused).
__device__ V texel4(const float4* img,int at) { const float4 v=img[at]; return vec(v.x,v.y,v.z); }
__device__ V bilinear4(const float4* img,int w,int h,float fx,float fy) {
    fx=clampf(fx,0.f,w-1.f); fy=clampf(fy,0.f,h-1.f);
    const int x0=int(fx), y0=int(fy), x1=min(x0+1,w-1), y1=min(y0+1,h-1);
    const float ax=fx-x0, ay=fy-y0;
    return mix3(mix3(texel4(img,y0*w+x0),texel4(img,y0*w+x1),ax),mix3(texel4(img,y1*w+x0),texel4(img,y1*w+x1),ax),ay);
}
__device__ unsigned rgba8(V rgb,float a) {
    return __float2uint_rn(sat(a)*255.f)<<24 | __float2uint_rn(sat(rgb.z)*255.f)<<16 |
           __float2uint_rn(sat(rgb.y)*255.f)<<8 | __float2uint_rn(sat(rgb.x)*255.f);
}
// History-only marker. An accidental collision with a valid bloom pixel
// skips one sample in a turn, without changing either frame's output.
constexpr unsigned invalidTurnPixel=0x00ffffffu;
// For a slow turn, take one more sample along the ray, never the output of a
// previous blend. A rotation has no parallax, so even the sky uses this flow.
__device__ void turnSample(const DisplayArgs& a,int x,int y,int rx,int ry,V& rgb,float& alpha) {
    float u,v;
    if(a.turn.classic) {
        const F4 p=a.turn.classic[ry*a.width+rx];
        if(p.w<=0.f) return;
        u=p.x-.5f; v=p.y-.5f;
    } else {
        const float2 d=tex2D<float2>(a.turn.motion,rx+.5f,a.height-ry-.5f);
        u=x+d.x*a.outW/a.width; v=y-d.y*a.outH/a.height;
    }
    if(!(u>=0.f && v>=0.f && u<a.outW-1 && v<a.outH-1)) return;
    const int ix=int(u), iy=int(v);
    const float fx=u-ix, fy=v-iy;
    V old=gray(0.f);
    float oldA=0.f;
    for(int j=0;j<2;++j) for(int i=0;i<2;++i) {
        const unsigned c=a.turn.previous[(iy+j)*a.outW+ix+i];
        if(c==invalidTurnPixel) return;
        const float w=(i?fx:1.f-fx)*(j?fy:1.f-fy)*(1.f/255.f);
        old=old+vec(float(c&255u),float((c>>8)&255u),float((c>>16)&255u))*w;
        oldA+=float(c>>24)*w;
    }
    const V delta=old-rgb;
    const float change=fmaxf(fabsf(oldA-alpha),fmaxf(maximum(delta),maximum(-delta)));
    // Classic samples are one render pixel apart, not one reconstructed display pixel.
    const float w=.46f*(1.f-smooth01(a.turn.classic?(change-.18f)*3.f:(change-.06f)*6.f));
    rgb=rgb+delta*w;
    alpha+=(oldA-alpha)*w;
}

// Premultiplied RGBA8: rgb = a T + (1-a) S, alpha = a; the composite then gives a T + (1-a)(S + dst).
__device__ unsigned packPremultiplied(const DisplayArgs& a,int at,int x,int y,V T,float A,V S) {
    V rgb=T*A+S*(1.f-A);
    if(a.still || a.turn.current) {
        const int rx=min(a.width-1,int((x+.5f)*a.width/float(a.outW))), ry=min(a.height-1,int((y+.5f)*a.height/float(a.outH)));
        const int kind=a.pixels[ry*a.width+rx].displayKind;
        const bool stable=kind!=DISPLAY_DYNAMIC && kind!=DISPLAY_SPRAY && kind!=DISPLAY_OPTICAL_SKY;
        if(a.turn.current) {
            a.turn.current[at]=stable?rgba8(rgb,A):invalidTurnPixel;
            if(a.turn.previous && stable) turnSample(a,x,y,rx,ry,rgb,A);
            return rgba8(rgb,A);
        }
        // A moving foreground is never a valid source for a newly revealed
        // surface. Mark its sample in the existing 16-bit alpha lane. The
        // reserved code is < 1/65535 from opaque and never used for display.
        constexpr unsigned invalid=65534u;
        if(!stable) {
            a.still[at]=make_ushort4(0,0,0,invalid);
            return rgba8(rgb,A);
        }
        if(a.staticFrames>1) {
            // A short hold for residual shadow / cutout shimmer. Resolve coverage with colour,
            // never spatially blur the image, and follow abrupt lighting changes immediately.
            const ushort4 p=a.still[at];
            const V old=vec(p.x,p.y,p.z)*(1.f/65535.f), delta=rgb-old;
            const float oldA=p.w*(1.f/65535.f);
            const float change=fmaxf(fabsf(A-oldA),fmaxf(maximum(delta),maximum(-delta)));
            const float t=p.w==invalid?1.f:fmaxf(1.f/min(8,a.staticFrames),smooth01((change-.10f)*4.f));
            rgb=mix3(old,rgb,t); A=oldA+(A-oldA)*t;
        }
        const unsigned qa=__float2uint_rn(sat(A)*65535.f);
        a.still[at]=make_ushort4(__float2uint_rn(sat(rgb.x)*65535.f),__float2uint_rn(sat(rgb.y)*65535.f),
                                 __float2uint_rn(sat(rgb.z)*65535.f),qa==invalid?65535u:qa);
    }
    return rgba8(rgb,A);
}
__device__ V glowAt(const DisplayArgs& a,int x,int y) {
    if(!a.look.bloomSum || (a.look.bloomAny && !*a.look.bloomAny)) return gray(0.f);
    return bilinear4(a.look.bloomSum,a.look.gw,a.look.gh,(x+.5f)*.5f-.5f,(y+.5f)*.5f-.5f);
}
// Integrate the half-resolution bloom over each raster texel. A single
// lookup misses small moving glints (one sample for 10x10 values at 4K).
// Edges use integer units of 1/(4*N) to share exact boundaries. The last
// source texel of an odd display covers half a pixel in this coordinate.
// A footprint smaller than one texel is ordinary bilinear interpolation.
struct GlowSpan {
    int first,last;
    float left,right,width;
};
template<int N> __device__ GlowSpan glowSpan(int i,int display,int source) {
    constexpr int unit=4*N;
    const int width=max(unit,2*display);
    // Standalone renders limit pixel count, so one axis can be very long.
    const long long lo=(2LL*i+1)*display-width/2,limit=1LL*source*unit-width;
    const long long start=lo<0?0:lo<limit?lo:limit;
    const long long end=start+width;
    const int first=int(start/unit),last=int((end-1)/unit);
    return {first,last,int((first+1LL)*unit-start)/float(unit),
            int(end-1LL*last*unit)/float(unit),width/float(unit)};
}
__device__ V glowAverage(const float4* src,int pitch,GlowSpan u,GlowSpan v) {
    V g=gray(0.f);
    for(int y=v.first;y<=v.last;++y) {
        const int row=y*pitch;
        V c=texel4(src,row+u.first)*u.left;
        for(int x=u.first+1;x<u.last;++x) c=c+texel4(src,row+x);
        if(u.last>u.first) c=c+texel4(src,row+u.last)*u.right;
        g=g+c*(y==v.first?v.left:y==v.last?v.right:1.f);
    }
    return g*(1.f/(u.width*v.width));
}
extern "C" __global__ void rasterGlow(DisplayArgs a,ushort4* dst) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x,y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=raster::glowWidth || y>=raster::glowHeight || !*a.look.bloomAny) return;
    const auto u=glowSpan<raster::glowWidth>(x,a.outW,a.look.gw);
    const auto v=glowSpan<raster::glowHeight>(y,a.outH,a.look.gh);
    // The raster pass merges in the same balanced space as develop().
    const V g=glowAverage(a.look.bloomSum,a.look.gw,u,v)*color3(a.look.balance);
    using raster::halfValue;
    dst[y*raster::glowWidth+x]=make_ushort4(halfValue(g.x),halfValue(g.y),halfValue(g.z),0);
}
// tap(uv) reads the input to this same post stage. The reconstruction,
// exposure, night look and bloom are stable while this kernel runs.
// The optional moving particle contribution stays outside history.
struct PostPixels {
    const DisplayArgs* args;
    float night;
    bool particles;
    __device__ V operator()(int x,int y) const {
        const DisplayArgs& a=*args;
        float alpha;
        V c=sourceColor(a,x,y,alpha);
        if(particles && a.precipitation) {
            const F4 layer=developedParticle(a.precipitation+y*a.outW+x);
            c=c*(1.f-layer.w)+color3(layer);
        }
        return (developNight(a,c,night)+glowAt(a,x,y))*color3(a.look.balance);
    }
};
template<bool grade> __device__ V develop(const DisplayArgs& a,V d,int x,int y,float night,bool rain=false) {
    d=d*color3(a.look.balance);
    if(grade) d=graphics::grade(a.shaders,a.view,d,x,y,a.outW,a.outH,PostPixels{&a,night,rain},a.perceptual,a.waterPath);
    return film::encode(d,a.rolloff,a.perceptual);
}

// If the centre missed, the denoised sample is sky. Shade just the
// covered fraction from neighbouring terrain, with its own fog and fade.
template<bool grade> __device__ V silhouetteColor(const DisplayArgs& a,int x,int y,float night,V glow,float& alpha) {
    V sum=gray(0.f);
    float area=0.f, weights=0.f;
    for(int j=-1;j<=1;++j) for(int i=-1;i<=1;++i) {
        if(unsigned(x+i)>=unsigned(a.width) || unsigned(y+j)>=unsigned(a.height)) continue;
        const int at=(y+j)*a.width+x+i;
        if(a.compositeDepth[at]>=raster::skyThreshold) continue;
        const float w=i && j?.5f:1.f, covered=w*a.albedo[at].w;
        const V lit=developNight(a,finitePost(color3(a.denoised[at])),night);
        sum=sum+mix3(develop<grade>(a,lit+glow,x,y,night),read3(a.fog.rgb),a.pixels[at].fog)*covered;
        area+=covered;
        weights+=w;
    }
    alpha*=area/fmaxf(weights,.5f);
    return sum*(1.f/fmaxf(area,1e-6f));
}

// The interpreter has a sizeable local stack. Keep it out of the common kernel even
// when an extension supplies transport programs but no display stage.
__device__ __forceinline__ void vote(const DisplayArgs& a,int x,int y,V c,float alpha) {
    const bool meter=a.reflected || alpha>.95f;
    const float albedoY=meter?meterAlbedo(a,x,y):0.f;
    const bool metered=albedoY>=METER_ALBEDO_MIN;
    if(metered) {   // lanes of a warp that fall into the same bin add their weights with one atomic
        const float Y=luminance(c)*(METER_GREY/fminf(albedoY,1.f));
        const float cx=(x+.5f)/a.outW-.5f, cy=(y+.5f)/a.outH-.5f;
        const int bin=exposureBin(log2f(fmaxf(Y,1e-12f)));
        const unsigned active=__activemask(), group=__match_any_sync(active,bin);
        const unsigned centre=__ballot_sync(active,cx*cx+cy*cy<.09f)&group;   // weight 2 in the centre, else 1
        if(int((threadIdx.y*blockDim.x+threadIdx.x)&31u)==__ffs(group)-1) atomicAdd(a.histogram+bin,unsigned(__popc(group)+__popc(centre)));
    }
}

// Lightning can arrive between two frames. Meter the actual reconstruction
// before bloom and display, without adapting the observer to a one-tick
// discharge. Reuse exactly the votes of the ordinary metering pass.
extern "C" __global__ void flashVotes(DisplayArgs a) {
    const int x=4*(blockIdx.x*blockDim.x+threadIdx.x);
    const int y=4*(blockIdx.y*blockDim.y+threadIdx.y);
    if(x>=a.outW || y>=a.outH) return;
    float alpha=0.f;
    V c=sourceColor(a,x,y,alpha);
    vote(a,x,y,c,alpha);
}
extern "C" __global__ void flashExposure(unsigned* bins,float* state,float ev,const float* adapted) {
    if(threadIdx.x) return;
    // Keep a bright flash (+0.35 EV), but do not brighten a scene already
    // metered for sunlight. No sky votes indoors means no change.
    state[0]=0.f;
    updateMeter(bins,state,ev+.35f,.25f);
    if(adapted[0]>0.f && (state[0]<=0.f || state[0]>adapted[0])) {
        state[0]=adapted[0];
        state[1]=adapted[1];
    }
}

template<bool grade> __device__ __forceinline__ void displayPixels(const DisplayArgs& a) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    const bool inside=x<a.outW && y<a.outH;
    float alpha=0.f;
    V c=inside?sourceColor(a,x,y,alpha):gray(0.f);
    // Exposure follows the reconstructed image (sparse 1/16 subset, centre weighted).
    // Reconstructed sky/leaf mixtures do not have the albedo of either surface.
    if(inside && a.histogram && !(x&3) && !(y&3)) vote(a,x,y,c,alpha);
    if(!inside) return;
    if(lunar::inFrame(a.moon.region,x,y)) c=lunarPixel(a,x,y,c,false);
    if(a.moon.returns && luminance(c)*exposureOf(a)>.065f) c=lunarGlint(a,x,y,c,false);
    const int at=y*a.outW+x;
    const float mean=a.exposureState?a.exposureState[1]:0.f;   // metered mean luminance (exposure pass)
    const float night=lookNightScene(mean,a.look.night);
    const V d=developNight(a,c,night);
    const V g=glowAt(a,x,y);
    // Where vanilla's sky shows through (alpha < 1) the bloom is added over it (premultiplied: S over the sky).
    const V clean=develop<grade>(a,d+g,x,y,night);
    V surface=clean;
    if(!a.dlssTex) {
        alpha=a.pixels[at].coverage;
        if(alpha>0.f && a.albedo[at].w==0.f) surface=silhouetteColor<grade>(a,x,y,night,g,alpha);
        else if(a.fog.invRange>0.f) surface=mix3(surface,read3(a.fog.rgb),a.pixels[at].fog);
    }
    unsigned packed=packPremultiplied(a,at,x,y,surface,alpha,alpha<1.f?film::encode(g*color3(a.look.balance),a.rolloff,a.perceptual):gray(0.f));
    // Store *only* the static scene above. Wind and the shutter integrate the particles; a
    // second temporal filter would leave bright trails in both DLSS and classic history.
    if(a.precipitation) {
        const F4 layer=developedParticle(a.precipitation+at);
        if(layer.w>0.f || (grade && (a.shaders.mask&graphics::PostReads))) {
            const V lit=developNight(a,c*(1.f-layer.w)+color3(layer),night);
            const V change=develop<grade>(a,lit+g,x,y,night,true)-clean;
            const float coverage=(packed>>24)*(1.f/255.f);
            packed=rgba8(rgbaVertex(packed)+change*coverage,coverage);
        }
    }
    a.output[at]=packed;
    if(a.outputDepth && a.compositeDepth) {
        a.outputDepth[at]=raster::outputDepth(x,y,a.outW,a.outH,a.width,a.height,
                                                  a.compositeDepth,a.pixels,a.atmosphere!=0);
    }
}

// The lens and lunar helpers take a shared read-only block. Keep its
// address in launch parameter space across the out-of-line calls.
extern "C" __global__ void display(const __grid_constant__ DisplayArgs a) { displayPixels<false>(a); }
extern "C" __global__ void displayGraded(const __grid_constant__ DisplayArgs a) { displayPixels<true>(a); }

// ---------------------------------------------------------------- Bloom pyramid (light look)
// Level 0 (half display size): the part of each pixel above the bloom threshold (display-relative, 2x2 box).
// any: set when some pixel is above it (warp-aggregated); the later passes do nothing without it.
extern "C" __global__ void bloomSource(const __grid_constant__ DisplayArgs a,float4* dst,int dw,int dh,unsigned* any) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    const bool inside=x<dw && y<dh;
    V sum=gray(0.f);
    if(inside) {
        const float e=exposureOf(a);
        for(int k=0;k<4;++k) {
            const int sx=min(a.outW-1,2*x+(k&1)), sy=min(a.outH-1,2*y+(k>>1));
            float alpha;
            V sample=sourceColor(a,sx,sy,alpha);
            if(lunar::inFrame(a.moon.region,sx,sy)) sample=lunarPixel(a,sx,sy,sample,true);
            if(a.moon.returns && luminance(sample)*e>.065f) sample=lunarGlint(a,sx,sy,sample,true);
            const V c=sample*e;
            sum=sum+lookExcess(c,LOOK_SKY_THRESHOLD+(LOOK_BLOOM_THRESHOLD-LOOK_SKY_THRESHOLD)*sat(alpha),a.rolloff);
        }
        dst[y*dw+x]=make_float4(sum.x*.25f,sum.y*.25f,sum.z*.25f,0.f);
    }
    const unsigned above=__ballot_sync(0xffffffffu,maximum(sum)>0.f);
    if(any && above && (threadIdx.x+threadIdx.y*blockDim.x)%32==unsigned(__ffs(above)-1)) atomicOr(any,1u);
}
// Next level: average of 4 bilinear taps of the finer level at (2x+.5 +- 1, 2y+.5 +- 1), i.e. the 4x4 box over finer
// texels 2x-1 .. 2x+2 (indices clamped like the taps' coordinates: identical results, 16 aligned loads).
extern "C" __global__ void bloomDown(const float4* src,int sw,int sh,float4* dst,int dw,int dh,const unsigned* any) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=dw || y>=dh || (any && !*any)) return;
    float4 sum=make_float4(0.f,0.f,0.f,0.f);
    for(int j=-1;j<=2;++j) {
        const int row=min(sh-1,max(0,2*y+j))*sw;
        for(int i=-1;i<=2;++i) {
            const float4 v=src[row+min(sw-1,max(0,2*x+i))];
            sum.x+=v.x; sum.y+=v.y; sum.z+=v.z;
        }
    }
    dst[y*dw+x]=make_float4(sum.x*(1.f/16.f),sum.y*(1.f/16.f),sum.z*(1.f/16.f),0.f);
}
// Summation from coarse to fine: dst = eta level + 3x3-tent upsample of the coarser sum (null at the coarsest level).
// The tent (weights 1 2 1 per axis on bilinear taps at fx + {-.5, 0, .5}, fx = (x+.5)/2 - .5) touches 3 coarse texels
// per axis: weights (5, 10, 1)/16 on c-1, c, c+1 for even x = 2c, (1, 10, 5)/16 for odd x (clamped indices: identical
// to the clamped taps), 9 loads instead of 36.
extern "C" __global__ void bloomUp(const float4* level,const float4* coarse,int cw,int ch,float eta,float4* dst,int dw,int dh,
                                   const unsigned* any) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=dw || y>=dh || (any && !*any)) return;
    const float4 l=level[y*dw+x];
    float vx=l.x*eta, vy=l.y*eta, vz=l.z*eta;
    if(coarse) {
        const int cx=x>>1, cy=y>>1;
        const float wx[3]={x&1?1.f:5.f,10.f,x&1?5.f:1.f}, wy[3]={y&1?1.f:5.f,10.f,y&1?5.f:1.f};
        float ux=0.f, uy=0.f, uz=0.f;
        for(int j=0;j<3;++j) {
            const int row=min(ch-1,max(0,cy+j-1))*cw;
            float rx=0.f, ry=0.f, rz=0.f;
            for(int i=0;i<3;++i) {
                const float4 v=coarse[row+min(cw-1,max(0,cx+i-1))];
                rx+=wx[i]*v.x; ry+=wx[i]*v.y; rz+=wx[i]*v.z;
            }
            ux+=wy[j]*rx; uy+=wy[j]*ry; uz+=wy[j]*rz;
        }
        vx+=ux*(1.f/256.f); vy+=uy*(1.f/256.f); vz+=uz*(1.f/256.f);
    }
    dst[y*dw+x]=make_float4(vx,vy,vz,0.f);
}

// Reconstructed incident-light meter. A broad bright region still protects the
// highlights, but a small lamp or a specular reflection can exceed the shoulder.
extern "C" __global__ void exposure(unsigned* bins,float* state,float ev,float elapsedMs) {
    if(!threadIdx.x) updateMeter(bins,state,ev,.25f,elapsedMs);
}
