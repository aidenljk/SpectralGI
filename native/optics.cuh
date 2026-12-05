#pragma once
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#include <cuda_runtime.h>
#define SG static __forceinline__ __device__
#else
#include "cuda_host.h"      // CPU build of the shared headers (offline renderer workers)
#define SG static inline
#endif
#include "shared.h"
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
SG float srgbToLinear(float x) { return x*(x*(x*.305306f+.682171f)+.0125229f); }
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
// Strength of the night look for a scene of metered mean luminance (radiance units), before the per-pixel part.
SG float lookNightScene(float mean,float night) {
    if(!(night>0.f) || !(mean>0.f)) return 0.f;
    return night*smooth01((log2f(LOOK_DARK_HI)-log2f(mean))*(1.f/(log2f(LOOK_DARK_HI)-log2f(LOOK_DARK_LO))));
}
// d: display-linear colour; scene: lookNightScene.
SG V lookNight(V d,float scene) {
    if(!(scene>0.f)) return d;
    const float l=fmaxf(luminance(d),0.f);
    const float t=scene*(1.f-smooth01((l-LOOK_DIM_LO)*(1.f/(LOOK_DIM_HI-LOOK_DIM_LO))));
    return mix3(d,lookNightTint()*l,t);
}
// The part of a display-linear colour above the bloom threshold (keeps its hue).
SG V lookExcess(V d,float threshold=LOOK_BLOOM_THRESHOLD) {
    const float l=luminance(d);
    return l>threshold?d*(1.f-threshold/l):gray(0.f);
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
// Histogram helpers (shared by the GPU passes and the CPU photo path): bin of a log2 luminance, a bin's level, and the
// robust mean of the 45..97th percentile (counts may be centre-weighted). bright: level of the 99th percentile.
SG int exposureBin(float ev) {
    const int b=int((ev-EXPOSURE_EV_MIN)*(EXPOSURE_BINS/EXPOSURE_EV_SPAN));
    return b<0?0:(b>EXPOSURE_BINS-1?EXPOSURE_BINS-1:b);
}
SG float exposureLevel(int i) { return EXPOSURE_EV_MIN+(i+.5f)*(EXPOSURE_EV_SPAN/EXPOSURE_BINS); }
SG bool exposureMean(const unsigned* bins,float& average,float& bright) {
    float total=0.f;
    for(int i=0;i<EXPOSURE_BINS;++i) total+=float(bins[i]);
    if(total<1.f) return false;
    const float lo=.45f*total,hi=.97f*total,top=.99f*total;
    float acc=0.f,sum=0.f,weight=0.f;
    bright=EXPOSURE_EV_MIN;
    for(int i=0;i<EXPOSURE_BINS;++i) {
        const float c=float(bins[i]), a=fmaxf(acc,lo), b=fminf(acc+c,hi), level=exposureLevel(i);
        if(b>a) { sum+=level*(b-a); weight+=b-a; }
        if(acc<top) bright=level;
        acc+=c;
    }
    if(weight<=0.f) return false;
    average=sum/weight;
    return true;
}
// Filmic shoulder (neutral white point) and sRGB encoding of a display-relative linear value.
SG float filmEncode(float x) {
    x=fmaxf(0.f,x);
    const float film=sat((x*(2.51f*x+.03f))/(x*(2.43f*x+.59f)+.14f));
    return sat(film<=.0031308f?12.92f*film:1.055f*powf(film,1.f/2.4f)-.055f);
}
SG V rgbaVertex(unsigned c) { return vec(c&255,(c>>8)&255,(c>>16)&255)*(1.f/255.f); }
SG unsigned hash32(unsigned x) {
    x^=x>>16; x*=0x7feb352dU; x^=x>>15; x*=0x846ca68bU; return x^(x>>16);
}
SG float random01(unsigned& state) {
    state=state*747796405u+2891336453u;
    unsigned x=((state>>((state>>28)+4))^state)*277803737u;
    return ((x^(x>>22))>>8)*(1.f/16777216.f);
}
SG V cosineDirection(V n,unsigned& seed) {
    float r=sqrtf(random01(seed)),a=2.f*PI*random01(seed),s,c;
    sincosf(a,&s,&c);
    V t=unit(cross3(fabsf(n.y)<.9f?vec(0,1,0):vec(1,0,0),n));
    return t*(r*c)+cross3(n,t)*(r*s)+n*sqrtf(fmaxf(0.f,1.f-r*r));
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
// Kinds: 0 opaque, 1 glass, 2 stained glass, 3 water, 4 cutout, 5 emissive, 6 ice, 7 thin film.
SG bool dielectric(unsigned m) { unsigned k=kind(m); return (k>=1 && k<=3) || k==6; }
// Thin translucent films (slime, honey): Fresnel + colour filter, no refraction or medium.
SG bool thinFilm(unsigned m) { return kind(m)==7; }
SG bool transmissive(unsigned m) { return dielectric(m) || thinFilm(m); }

// Three representative wavelengths (red, green, blue). The water and crown-glass
// indices are close together deliberately: a parallel slab exits parallel.
SG float indexOf(unsigned m,int band) {
    if(kind(m)==3) return band==0?1.3311f:band==2?1.3371f:1.3335f;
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
    const V plains=vec(3.010f,1.704f,.2549f); // -log(linear(0x3F76E4))
    return vec(a.x*clampf(-logf(fmaxf(c.x,.002f))/plains.x,.35f,4.f),
               a.y*clampf(-logf(fmaxf(c.y,.002f))/plains.y,.35f,4.f),
               a.z*clampf(-logf(fmaxf(c.z,.002f))/plains.z,.35f,4.f));
}
// Clear pool/lake water: scattering is ~10x weaker than absorption in red.
SG V waterScattering() { return vec(.010f,.014f,.020f); }
SG V extinction(unsigned m) {
    if(kind(m)==3) return waterAbsorption(m)+waterScattering();
    if(kind(m)==1) return vec(.008f,.003f,.005f);
    if(kind(m)==6) return vec(.060f,.025f,.010f);
    if(kind(m)==2) {
        V c=rgb24(m>>8);
        return vec(-logf(.15f+.845f*c.x),-logf(.15f+.845f*c.y),-logf(.15f+.845f*c.z));
    }
    return gray(0.f);
}
SG V beer(unsigned medium,float distance) {
    if(!dielectric(medium)) return gray(1.f);
    V a=extinction(medium)*(-distance);
    return vec(expf(a.x),expf(a.y),expf(a.z));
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
    float t=reach/fmaxf(air+thick,1e-6f);
    #pragma unroll 1
    for(int i=0;i<6;++i) {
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
// phase: WAVE_PHASES offsets of the floating origin (wavePhases() in shared.h), so the waves are a function of the
// world position and do not jump when the origin moves; null = origin at 0.
SG V waterNormal(V n,V p,float time,const float* phase) {
    if(fabsf(n.y)<.92f || time<0.f) return n;
    // Directional gravity waves with deep-water dispersion (omega^2 = g k, 1 block = 1 m),
    // slowed for sheltered pools. Steepness is the slope amplitude A*k of each train.
    // (Constants shared with wavePhases() in shared.h: keep them in step.)
    const float dirX[5]={.96f,-.55f,.32f,-.89f,.71f}, dirZ[5]={.28f,.83f,-.95f,-.45f,.70f};
    const float wavelength[5]={5.3f,3.1f,1.9f,1.17f,.73f};
    const float steepness[5]={.030f,.026f,.019f,.013f,.008f};
    // With `phase` the time terms are already in it (wavePhases, double precision on the host); without, the old form.
    const float pa=phase?phase[0]:.13f*time, pb=phase?phase[1]:-.11f*time;
    float x=p.x+.35f*sinf(.21f*p.z+pa), z=p.z+.35f*sinf(.19f*p.x+pb);
    float dx=0.f,dz=0.f;
    for(int i=0;i<5;++i) {
        float k=2.f*PI/wavelength[i], omega=.55f*sqrtf(9.8f*k);
        float s=steepness[i]*cosf(k*(dirX[i]*x+dirZ[i]*z)+1.7f*i+(phase?phase[2+i]:-omega*time));
        dx+=s*dirX[i]; dz+=s*dirZ[i];
    }
    V out=unit(vec(-dx,1.f,-dz));
    return n.y>0?out:-out;
}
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
SG Interface interfaceAt(V dir,V ng,V point,unsigned material,Boundary b,int band,float time,const float* phase) {
    V face=dot3(dir,ng)<0.f?ng:-ng;
    V optical=kind(material)==3?waterNormal(face,point,time,phase):face;
    float ni=indexOf(b.from,band),nt=indexOf(b.to,band);
    Interface f=solveInterface(dir,optical,ni,nt);
    // Bump mapping cannot move a ray across the opposite geometric hemisphere.
    if(dot3(dir,optical)>-.001f || dot3(f.reflected,face)<=0.f ||
       (f.fresnel<1.f && dot3(f.refracted,face)>=0.f))
        f=solveInterface(dir,face,ni,nt);
    return f;
}
