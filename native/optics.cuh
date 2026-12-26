#pragma once
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#include <cuda_runtime.h>
#define SG static __forceinline__ __device__
#else
#include "cuda_host.h"      // CPU build of the shared headers (offline renderer workers)
#define SG static inline
#endif
// The live walks benefit from folding optical calls into their callers.
// Offline PTX shares large routines across eye and light paths. Inlining
// them duplicates code, particularly in the mutation kernel.
#if (defined(__CUDACC__) || defined(__CUDACC_RTC__)) && !defined(SPECTRALGI_RGB_WALK) && !defined(SPECTRALGI_PACKET)
#define SG_OPTICAL static __device__ __noinline__
#else
#define SG_OPTICAL SG
#endif
// The fixed four-lane kernel is near a register threshold. Keep its
// waterfall and sun-guide functions separate. The single-lane kernel
// and the programmable walks save more state by expanding both.
#if defined(SPECTRALGI_PACKET) && (defined(SG_TRANSMIT) || !defined(SG_FIXED_WALK))
#define SG_WATER_CALL SG
#elif defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_WATER_CALL static __device__ __noinline__
#else
#define SG_WATER_CALL static inline
#endif
#include "shared.h"
#include "srgb.h"
constexpr float PI = 3.14159265358979323846f;
using V = float3;
SG V vec(float x,float y,float z) { return make_float3(x,y,z); }
SG V gray(float a) { return vec(a,a,a); }
SG V operator+(V a,V b) { return vec(a.x+b.x,a.y+b.y,a.z+b.z); }
SG V operator-(V a,V b) { return vec(a.x-b.x,a.y-b.y,a.z-b.z); }
SG V operator-(V a) { return vec(-a.x,-a.y,-a.z); }
SG V operator*(V a,V b) { return vec(a.x*b.x,a.y*b.y,a.z*b.z); }
SG V operator*(V a,float b) { return vec(a.x*b,a.y*b,a.z*b); }
SG V operator/(V a,float b) { return a*(1.0f/b); }
SG float dot3(V a,V b) { return a.x*b.x+a.y*b.y+a.z*b.z; }
SG V cross3(V a,V b) { return vec(a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x); }
SG V unit(V a) { return a*rsqrtf(fmaxf(dot3(a,a),1.0e-22f)); }
SG float clampf(float x,float lo,float hi) { return fminf(hi,fmaxf(lo,x)); }
SG float sat(float x) { return clampf(x,0.f,1.f); }
SG V mix3(V a,V b,float t) { return a*(1.f-t)+b*t; }
SG float maximum(V a) { return fmaxf(a.x,fmaxf(a.y,a.z)); }
SG float component(V a,int c) { return c==0?a.x:(c==1?a.y:a.z); }
SG V color3(F4 a) { return vec(a.x,a.y,a.z); }
SG F4 four(V a,float w) { return {a.x,a.y,a.z,w}; }
SG V read3(const float* f) { return vec(f[0],f[1],f[2]); }
SG V position(Vertex a) { return vec(a.x,a.y,a.z); }
SG float luminance(V a) { return dot3(a,vec(.2126f,.7152f,.0722f)); }
SG V linear(V c) { return vec(srgbToLinear(c.x),srgbToLinear(c.y),srgbToLinear(c.z)); }
SG V rgb24(unsigned c) { return vec((c>>16)&255,(c>>8)&255,c&255)*(1.f/255.f); }

// ---------------------------------------------------------------- Light look (display post-process)
// Not a model of the eye: a game-style impression of strong and weak light on top of the automatic exposure.
// Strong light: bloom. The part of the display-linear image above LOOK_BLOOM_THRESHOLD (what the display cannot show)
// spreads over a mip pyramid (post.cu bloomSource / bloomDown / bloomUp; offline.cpp lookImage for photos), level k
// weighted LOOK_BLOOM x LOOK_BLOOM_DECAY^k (normalised over the levels): a tight core and a wide soft halo.
// Weak light: in a dark scene (metered mean luminance between LOOK_DARK_HI and LOOK_DARK_LO radiance: night, caves)
// the pixels that are dim on screen lose saturation towards a cool grey of the same luminance, up to LOOK_NIGHT; what
// a torch or lamp lights brightly keeps its colour (a moonlit field goes grey-blue, the torch-lit wall stays warm).
constexpr float LOOK_BLOOM_THRESHOLD=1.f, LOOK_BLOOM_DECAY=.7f;
constexpr float LOOK_DARK_HI=.1f, LOOK_DARK_LO=.01f;          // scene mean: no night look above HI, full below LO
constexpr float LOOK_DIM_LO=.015f, LOOK_DIM_HI=.15f;           // display luminance: full night look below LO, none above HI
SG V lookNightTint() { return vec(.82f,1.03f,1.28f); }           // luminance ~1
SG float smooth01(float t) { t=sat(t); return t*t*(3.f-2.f*t); }
#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
// High-sun camera white, measured on a horizontal 18% card in the
// built-in atmosphere. The equal-energy observer remains the working
// space for every path. Scale the display RGB primaries to the card's
// luminance. Leave authored illuminants and custom sensors untouched.
inline V daylightGains(const float* c,graphics::Mask stages) {
    using namespace graphics;
    constexpr Mask authored=bit(Sky)|bit(Key)|bit(Illuminant)|bit(Sensor)|bit(SkyBands);
    if(c[C_OPTIONS]!=OPTION_TAG || !(int(c[C_OPTIONS+1]-OPTION_VERSION)&OPT_DAYLIGHT_BALANCE) ||
       !(unsigned(c[C_FEATURES])&SKY_MODEL) || (stages&authored) || !(c[C_DAYLIGHT]>0.f)) return gray(1.f);
    const V sun=vec(c[C_SUN],c[C_SUN+1],c[C_SUN+2]);
    if(!(sun.y>0.f)) return gray(1.f);
    const float elevation=sun.y/sqrtf(dot3(sun,sun));
    // From 15 to 40 degrees. Preserve the color of sunset and twilight.
    const float weight=smooth01((elevation-.258819f)/(.642788f-.258819f))*sat(c[C_DAYLIGHT]);
    const V card=vec(.879f,1.f,.965f);
    const float y=luminance(card);
    return mix3(gray(1.f),vec(y/card.x,y,y/card.z),weight);
}
#endif
// Strength of the night look for a scene of metered mean luminance (radiance units), before the per-pixel part.
SG float lookNightScene(float mean,float night) {
    if(!(night>0.f) || !(mean>0.f)) return 0.f;
    return night*smooth01((log2f(LOOK_DARK_HI)-log2f(mean))*(1.f/(log2f(LOOK_DARK_HI)-log2f(LOOK_DARK_LO))));
}
// Only the celestial night profiles use radiometric starlight levels.
// Fade through civil twilight. The input sun direction may be unnormalised.
SG float nightFoot(const float* c) {
    if(!(unsigned(c[C_FEATURES])&(LUNAR_PROFILE|STELLAR_SKY)) || !(c[C_SUN+1]<0.f)) return 0.f;
    const float x=c[C_SUN], y=c[C_SUN+1], z=c[C_SUN+2];
    return smooth01(-10.f*y/sqrtf(x*x+y*y+z*z));
}
// d: display-linear colour. Compress the very bottom of the response
// before the film curve to retain faint terrain on an 8-bit monitor.
// Add A*l/(l+b)/(1+l/c), fading out at the lamp threshold. A very
// small b brings the first few photons up fast, but compresses an
// unlit storm into a narrow grey band. The adapted curve keeps the
// middle of that band and reserves more contrast on both sides.
SG V lookNight(V d,float scene,float foot,float adaptedExposure=0.f) {
    if(!(scene>0.f)) return d;
    const float l=fmaxf(luminance(d),0.f);
    const float t=scene*(1.f-smooth01((l-LOOK_DIM_LO)*(1.f/(LOOK_DIM_HI-LOOK_DIM_LO))));
    // The meter can lift moonlit snow clear of the dim display range.
    // Extend the colour response in scene units, leaving the toe alone.
    // Taper it for warm sources, high radiance and very bright pixels.
    float colour=t;
    if(adaptedExposure>0.f && foot>0.f && l>LOOK_DIM_LO && l<.5f) {
        const float faint=smooth01((.014f-l/adaptedExposure)/.009f);
        const float neutral=smooth01((.68f-(d.x-d.z)/l)/.44f);
        const float shoulder=smooth01((.5f-l)/.34f);
        colour+=(scene-t)*foot*faint*neutral*shoulder;
    }
    V dim=mix3(d,lookNightTint()*l,colour);
    if(foot>0.f && t>0.f && l>0.f) {
        const float amount=foot*t;
        const float gain=adaptedExposure>0.f ?
            1.f+amount*.060f/((l+.002f)*(1.f+l/.050f)) :
            1.f+amount*.037f/((l+.00042f)*(1.f+l/.048f));
        dim=dim*gain;
    }
    return dim;
}
// The part of a display-linear colour above the bloom threshold (keeps its hue).
SG V lookExcess(V d,float threshold=LOOK_BLOOM_THRESHOLD,float rolloff=0.f) {
    const float l=luminance(d);
    if(!(l>threshold)) return gray(0.f);
    const float e=l-threshold;
    // Keep highlights out of the neighbouring shadows. The logarithmic response
    // has unit slope at the threshold. It is applied only to the display image.
    const float r=rolloff*(1.f/8.f);
    return d*((r>0.f?log1pf(r*e)/r:e)/l);
}
// Precede the original display curve with a smooth shoulder. One shared RGB scale
// holds hue instead of clipping the channels in sequence. The slope is 1 at white
// and the tail remains strictly increasing for every finite highlight. No change
// to exposure, the raw film, the denoiser or the colour sent to a pack.
SG V filmShoulder(V d,float rolloff) {
    const float peak=maximum(d);
    if(rolloff<=0.f || !(peak>1.f)) return d;
    const float t=log1pf((peak-1.f)*rolloff);
    const float mapped=1.f+t/(rolloff*(1.f+.25f*t));
    return d*(mapped/peak);
}
// Real time, where vanilla's sky shows (traced alpha 0) the traced sky is not on screen: only what is far above it
// blooms there (sun, moon: thousands of times display white). The traced sky's bright horizon band crossed the
// surface threshold in the morning (higher exposure once the whole render distance is traced) and drew a glowing
// line along vanilla's horizon.
constexpr float LOOK_SKY_THRESHOLD=8.f;
// Weights of the pyramid levels (level 0 = half size) for a total bloom strength.
SG void lookBloomWeights(float bloom,float* eta) {
    float sum=0.f, w=1.f;
    for(int k=0;k<LOOK_LEVELS;++k) { eta[k]=w; sum+=w; w*=LOOK_BLOOM_DECAY; }
    for(int k=0;k<LOOK_LEVELS;++k) eta[k]*=bloom/sum;
}
SG float displayEncode(float film) {
    return sat(film<=.0031308f?12.92f*film:1.055f*powf(film,1.f/2.4f)-.055f);
}
// Filmic shoulder (neutral white point) and sRGB encoding of a display-relative linear value.
SG float filmEncode(float x) {
    x=fmaxf(0.f,x);
    const float film=sat((x*(2.51f*x+.03f))/(x*(2.43f*x+.59f)+.14f));
    return displayEncode(film);
}
SG V rgbaVertex(unsigned c) { return vec(c&255,(c>>8)&255,(c>>16)&255)*(1.f/255.f); }
SG unsigned hash32(unsigned x) {
    x^=x>>16; x*=0x7feb352dU; x^=x>>15; x*=0x846ca68bU; return x^(x>>16);
}
SG unsigned randomWord(unsigned& state) {
    state=state*747796405u+2891336453u;
    unsigned x=((state>>((state>>28)+4))^state)*277803737u;
    return x^(x>>22);
}
SG float random01(unsigned& state) {
    return (randomWord(state)>>8)*(1.f/16777216.f);
}
// A negative primary-space mutation just below zero can round to
// exactly one on subtraction. The sample domain is periodic and
// half-open. Keep every dimension in it, including CDF inputs.
SG float wrapSample(float v) {
    const float u=v-floorf(v);
    return u<1.f?u:0.f;
}
SG V cosineDirection(V n,unsigned& seed) {
    float r=sqrtf(random01(seed)),a=2.f*PI*random01(seed),s,c;
    sincosf(a,&s,&c);
    V t=unit(cross3(fabsf(n.y)<.9f?vec(0,1,0):vec(1,0,0),n));
    return t*(r*c)+cross3(n,t)*(r*s)+n*sqrtf(fmaxf(0.f,1.f-r*r));
}
// A collision just before a wall can round onto the wall, especially
// far from the origin. Its next shadow ray then starts on the outside.
// A surface has the same problem on a shared edge. Keep components
// tangent to the hit face on the incoming side. Do this on every axis
// at a phase vertex. Offsets along the normal are handled separately.
SG float towardsOrigin(float v,float d,float t) {
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
    return d>0.f?__fmaf_rd(d,t,v):__fmaf_ru(d,t,v);
#else
    const double x=double(v)+double(d)*t;
    const float p=float(x);
    return (double(p)-x)*d>0.?std::nextafter(p,v):p;
#endif
}
SG V onSegment(V o,V d,float t,V n=gray(0.f)) {
    // The intersection distance may itself have rounded up one ulp.
    const float inner=__uint_as_float(__float_as_uint(t)-(t>0.f));
    return vec(n.x!=0.f?o.x+d.x*t:towardsOrigin(o.x,d.x,inner),
               n.y!=0.f?o.y+d.y*t:towardsOrigin(o.y,d.y,inner),
               n.z!=0.f?o.z+d.z*t:towardsOrigin(o.z,d.z,inner));
}
SG V offsetPoint(V p,V ng,V out) {
    // The sign always follows the outgoing geometric hemisphere, including TIR.
    float e=fmaxf(.00045f,1.8e-7f*fmaxf(fabsf(p.x),fmaxf(fabsf(p.y),fabsf(p.z))));
    return p+ng*(dot3(out,ng)>=0.f?e:-e);
}
// Past a surface along the ray itself, so the next segment stays on the same line: a connection
// to a point must end at that point (an offset along the normal moves the line sideways).
SG V stepAlong(V p,V ng,V dir) {
    float e=fmaxf(.00045f,1.8e-7f*fmaxf(fabsf(p.x),fmaxf(fabsf(p.y),fabsf(p.z))));
    return p+dir*(e/fmaxf(fabsf(dot3(dir,ng)),.05f));
}
SG unsigned kind(unsigned material) { return material&255u; }
// Materials.classify("tinted_glass"): the only glass whose texture frame is kept (scene.cuh unpack).
constexpr unsigned TINTED_GLASS=0x53505e02u;
// Kinds: 0 opaque, 1 glass, 2 stained glass, 3 water, 4 cutout, 5 emissive,
// 6 ice, 7 thin film, 8 horizon, 9 diffusing solid, 10 foam, 11 airborne drop.
// A liquid drop inherits the refractive index and absorption of water,
// but has no biome, surface waves, pane contacts or planar sun proposal.
SG bool waterIndexKind(unsigned m) { return kind(m)==3 || kind(m)==LIQUID_DROP; }
SG bool dielectric(unsigned m) { unsigned k=kind(m); return (k>=1 && k<=3) || k==6 || k==LIQUID_DROP; }
// Thin translucent films (slime, honey): Fresnel + colour filter, no refraction or medium.
SG bool thinFilm(unsigned m) { return kind(m)==7; }
SG bool transmissive(unsigned m) { return dielectric(m) || thinFilm(m); }

// Three representative wavelengths (red, green, blue). The water and crown-glass
// indices are close together deliberately: a parallel slab exits parallel.
SG float indexOf(unsigned m,int band) {
    if(waterIndexKind(m)) return band==0?1.3311f:band==2?1.3371f:1.3335f;
    if(kind(m)==1 || kind(m)==2) return band==0?1.51432f:band==2?1.52238f:1.51852f;
    if(kind(m)==6) return band==0?1.3070f:band==2?1.3135f:1.3098f;
    return 1.f;
}
// Water carries its biome tint (sRGB, upper 24 bits). The vanilla plains tint maps to
// the reference coefficients; other biomes scale absorption by their optical density.
SG V waterAbsorption(unsigned m) {
    V a=vec(.30f,.085f,.045f);  // per Minecraft block (~1 m)
    unsigned tint=m>>8;
    if(!tint) return a;
    V c=linear(rgb24(tint));
    const V plains=vec(3.00161824f,1.70835123f,.25383189f); // -log(linear(0x3F76E4))
    return vec(a.x*clampf(-logf(fmaxf(c.x,.002f))/plains.x,.35f,4.f),
               a.y*clampf(-logf(fmaxf(c.y,.002f))/plains.y,.35f,4.f),
               a.z*clampf(-logf(fmaxf(c.z,.002f))/plains.z,.35f,4.f));
}
// Clear pool/lake water: scattering is ~10x weaker than absorption in red.
SG V waterScattering() { return vec(.010f,.014f,.020f); }
SG V extinction(unsigned m) {
    if(kind(m)==3) return waterAbsorption(m)+waterScattering();
    if(kind(m)==LIQUID_DROP) return waterAbsorption(0);
    if(kind(m)==1) return vec(.008f,.003f,.005f);
    if(kind(m)==6) return vec(.060f,.025f,.010f);
    if(kind(m)==2) {
        V c=rgb24(m>>8);
        return vec(-logf(.15f+.845f*c.x),-logf(.15f+.845f*c.y),-logf(.15f+.845f*c.z));
    }
    return gray(0.f);
}
struct Media { unsigned current, outer; };
struct Boundary { unsigned from,to; Media next; };
// One optical medium: the kinds match and, for stained glass, the colour too (water of two biomes is one medium).
SG bool sameMedium(unsigned a,unsigned b) { return kind(a)==kind(b) && (kind(a)!=2 || a==b); }
// contact: the medium on the other side of a face shared by two adjacent volumes, or 0.
SG Boundary boundary(Media m,unsigned material,bool geometricFront,unsigned contact=0) {
    // Do not pop for a reflection. Recover an unmatched back face on camera rays
    // born inside a volume; an opaque attachment simply terminates the segment.
    if(kind(material)==1 || kind(material)==6) material=kind(material);
    // Two different transmissive blocks side by side (stained glass of two colours, glass against
    // ice): the game draws one quad per block on the same plane and a ray meets either of them.
    // Both describe the same interface, own medium <-> contact medium. Nothing is nested, so nothing
    // is kept as the outer medium. Read as a nested volume, the ray either left into a layer of air
    // that is not there, or kept the first block's medium as "outer" and fell back into it in open air.
    if(contact) {
        unsigned from=material,to=contact;
        if(m.current && sameMedium(m.current,contact)) { from=m.current; to=material; }
        else if(m.current && sameMedium(m.current,material)) from=m.current;
        else if(geometricFront) { from=contact; to=material; }   // state unknown (camera born inside): trust the face
        return {from,to,{to,0}};
    }
    // Adjacent water quads from different biomes are one medium.
    if(m.current && kind(m.current)==kind(material) && (kind(material)!=2 || m.current==material))
        return {m.current,m.outer,{m.outer,0}};
    if(!geometricFront && !m.current && kind(material)!=3)
        return {material,0,{0,0}};
    return {m.current,material,{material,m.current}};
}
// ---- A light path through one parallel slab (pane, glass wall, ice sheet) between two points.
// It leaves at an angle theta to the slab normal, crosses `air` blocks outside the slab and `thick`
// blocks inside it (relative index n) and has then moved sideways by
//   reach = air tan(theta) + thick tan(theta'),   sin(theta) = n sin(theta').
// slabTangent returns tan(theta) for a given reach. reach is increasing and concave in tan(theta),
// so Newton's method from the chord converges monotonically.
SG float slabTangent(float reach,float air,float thick,float n) {
    // Both expressions bound the root from below. At grazing incidence
    // the slab can move a ray at most thick / sqrt(n^2-1) sideways. This
    // bound matters when the layer of air is only a few millimetres.
    float t=reach/fmaxf(air+thick/n,1e-6f);
    if(air>1.e-6f && n>1.f)
        t=fmaxf(t,(reach-thick*rsqrtf(n*n-1.f))/air);
    #pragma unroll 1
    for(int i=0,steps=air<thick*.02f?10:6;i<steps;++i) {
        float q=n*n+(n*n-1.f)*t*t, r=sqrtf(q);
        t=fmaxf(0.f,t-(air*t+thick*t/r-reach)/(air+thick*n*n/(q*r)));
    }
    return t;
}
// Solid angle at the start of that path per unit area facing it at its end: what 1/distance^2 is
// for a straight connection (thick = 0 gives exactly that).
SG float slabSpread(float tangent,float air,float thick,float n) {
    float q=n*n+(n*n-1.f)*tangent*tangent, r=sqrtf(q);
    return 1.f/(fmaxf((air+thick/r)*(air+thick*n*n/(q*r)),1e-12f)*(1.f+tangent*tangent));
}
#include "waves.cuh"

struct Interface { V reflected,refracted; float fresnel,eta; };
SG Interface solveInterface(V in,V normal,float ni,float nt) {
    float cosI=clampf(-dot3(in,normal),0.f,1.f),eta=ni/nt;
    V reflected=in+normal*(2.f*cosI);
    float sinT2=eta*eta*fmaxf(0.f,1.f-cosI*cosI);
    if(sinT2>=1.f) return {reflected,gray(0.f),1.f,eta};
    float cosT=sqrtf(1.f-sinT2);
    float rs=(ni*cosI-nt*cosT)/fmaxf(1.e-8f,ni*cosI+nt*cosT);
    float rp=(nt*cosI-ni*cosT)/fmaxf(1.e-8f,nt*cosI+ni*cosT);
    return {reflected,in*eta+normal*(eta*cosI-cosT),.5f*(rs*rs+rp*rp),eta};
}
#include "transport/wave_frame.cuh"
SG Interface interfaceAt(V dir,V ng,V point,unsigned material,Boundary b,int band,float time,
                         const WaveField& waves,bool displaced=false,V* solved=nullptr) {
    const V face=dot3(dir,ng)<0.f?ng:-ng;
    const float ni=indexOf(b.from,band),nt=indexOf(b.to,band);
    if(kind(material)!=3) {
        if(solved) *solved=face;
        return solveInterface(dir,face,ni,nt);
    }
    const V n=waveFrame::normal(face,waterNormal(slopeBase(face,displaced),point,time,waves));
    if(solved) *solved=n;
    return waveFrame::solve(dir,face,n,ni,nt);
}
