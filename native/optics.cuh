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

// ---------------------------------------------------------------- Human eye model (display)
// Calibration: our zenith sun irradiance (green 12.6) stands for 105 klx (bright sunlight 100-110 klx), so 1 radiance
// unit = 8333 cd/m^2 (the clear sky then comes out at ~5-6 kcd/m^2, measured 3-10 kcd/m^2; an 18% grey card in full sun
// at ~6 kcd/m^2, measured ~5 kcd/m^2).
constexpr float EYE_CD_PER_UNIT=8333.f;
// Display: adapted to 25 cd/m^2 (a 100-200 cd/m^2 screen in a dim room), diffuse white at 100 cd/m^2 = 1.0 before the
// filmic shoulder (the old exposure put the scene's adaptation level at .25: the same place at moderate light levels).
constexpr float EYE_DISPLAY_ADAPT=25.f, EYE_DISPLAY_WHITE=100.f;
// Cone semi-saturation (cd/m^2) at a photopic adaptation level A: Hunt's luminance adaptation as used by Pattanaik,
// Tumblin, Yee & Greenberg 2000 ("Time-dependent visual adaptation for fast realistic image display"): k = 1/(5A+1),
// sigma = 12.9223 A / (k^4 A + .171 (1-k^4)^2 A^(1/3)). sigma ~ 75.6 A^(2/3) in daylight: adaptation is PARTIAL there
// (a scene of 10x the luminance gives the adapted eye ~2.15x the signal - why noon looks brighter than an office
// even after adaptation, the Stevens/Hunt effects), and it flattens to 12.9 cd/m^2 below ~.1 cd/m^2 (cones cannot
// adapt further: they stop seeing).
SG float eyeSigmaCone(float A) {
    A=fmaxf(A,1e-9f);
    const float k=1.f/(5.f*A+1.f), k4=k*k*k*k, c=1.f-k4;
    return 12.9223f*A/fmaxf(k4*A+.171f*c*c*cbrtf(A),1e-30f);
}
// Rod detection threshold against an adapting scotopic luminance (log10 scotopic cd/m^2 in and out): Ferwerda,
// Pattanaik, Shirley & Greenberg 1996 ("A model of visual adaptation for realistic image synthesis", fit to Aguilar &
// Stiles' rod increment thresholds). Constant (absolute threshold, no further gain) below 10^-3.94, Weber above 10^-1.44.
// The cone version (Blackwell's data) is kept for diagnostics; the display uses eyeSigmaCone for cones.
SG float eyeTviCone(float logLa) {
    if(logLa<=-2.6f) return -.72f;
    if(logLa>=1.9f) return logLa-1.255f;
    return powf(.249f*logLa+.65f,2.7f)-.72f;
}
SG float eyeTviRod(float logLa) {
    if(logLa<=-3.94f) return -2.86f;
    if(logLa>=-1.44f) return logLa-.395f;
    return powf(.405f*logLa+1.6f,2.18f)-2.86f;
}
// Share of cone (photopic) vision at a photopic adapting luminance: the mesopic weighting x of ISO/CIE 23539:2023
// (MOVE model, average of the blue- and red-rich source rows: .065 at .01 cd/m^2, .38 at .1, .69 at 1, .98 at 10),
// 0 at the scotopic limit 10^-3 cd/m^2 and 1 from 10^1.5.
SG float eyePhotopicShare(float logLa) {
    const float xs[6]={-3.f,-2.f,-1.f,0.f,1.f,1.5f}, ys[6]={0.f,.065f,.38f,.69f,.98f,1.f};
    if(logLa<=xs[0]) return 0.f;
    for(int i=1;i<6;++i) if(logLa<=xs[i]) return ys[i-1]+(ys[i]-ys[i-1])*(logLa-xs[i-1])/(xs[i]-xs[i-1]);
    return 1.f;
}
// Scotopic luminance of linear sRGB (same units): Larson, Rushmeier & Piatko 1997, V = Y (1.33 (1 + (Y+Z)/X) - 1.68).
SG float eyeScotopic(V c) {
    const float X=.4124f*c.x+.3576f*c.y+.1805f*c.z, Y=.2126f*c.x+.7152f*c.y+.0722f*c.z, Z=.0193f*c.x+.1192f*c.y+.9505f*c.z;
    if(!(X>1e-12f) || !(Y>0.f)) return 0.f;
    return fmaxf(Y*(1.33f*(1.f+(Y+Z)/X)-1.68f),0.f);
}
// Rod vision has no colour and reads bluish: the scotopic image takes chromaticity (x, y) = (.25, .25) (Thompson,
// Shirley & Ferwerda 2002, "A spatial post-processing algorithm for images of night scenes"), as linear sRGB at Y = 1.
SG V eyeNightTint() { return vec(.7062f,.9899f,1.9657f); }
// Exposure state written by the exposure pass (EYE_STATE_FLOATS floats): [0] the effective scale (display-relative per
// radiance unit: what every other user calls "the exposure"), [1] metered mean, [2] diagnostics, [3] scotopic scale (per
// scotopic radiance unit), [4] photopic share x, [5] cone adaptation (cd/m^2), [6] rod adaptation (scotopic cd/m^2),
// [7] cone pigment B, [8] rod pigment B, [9] photopic scale, [10] S/P ratio of the metered light, [11] eye model on (1);
// EYE_STATE_FLOATS (shared.h) in all.
// Mean display level (display white 1) of a scene the eye has adapted to is limited softly to this: a display cannot
// show daylight's brightness, so brighter scenes are offset down to its range (Pattanaik et al. 2000, display rule 3),
// but only above a high-key level, leaving sunlit whites clipped and the excess to the glare.
constexpr float EYE_MEAN_CAP=.45f;
// Display-relative linear colour of scene radiance c for the eye state: cones keep colour, rods (scotopic luminance)
// are seen without colour in the bluish night tint, mixed by the mesopic share x.
SG V eyeDisplayLinear(V c,const float* state) {
    const float sp=state[9], ss=state[3], x=state[4];
    V out=c*(sp*x);
    if(x<1.f) out=out+eyeNightTint()*(eyeScotopic(c)*ss*(1.f-x));
    return out;
}
// One step of adaptation (dt seconds) towards the metered scene: robust mean of log2 photopic luminance (radiance
// units) and the S/P ratio of the metered light (scotopic / photopic luminance; ~2.5 daylight and moonlight, ~1.3 a torch).
// Neural adaptation (Pattanaik et al. 2000): exponential filters of the adapting level, t0 = 80 ms (cones), 150 ms (rods).
// Photopigment (Rushton's bleaching kinetics with Hunt's constants, as in Pattanaik et al. 2000): dB/dt = (1-B)/tau -
// B G/(Gh tau), steady state B = Gh/(Gh+G), Gh = 2e6 cd/m^2 (cones) / .04 scotopic cd/m^2 (rods), regeneration tau 110 s /
// 400 s. The display scales use B relative to the steady state of the current level (the steady-state scales come from
// sigma / threshold models that already include it): rods bleached by daylight need minutes in the dark before they
// see again (dark adaptation), stepping into light after the dark briefly over-responds (dazzle).
// Cones: response matching L/sigma (eyeSigmaCone) between the scene and a display viewer adapted to 25 cd/m^2 (white
// 100), with the soft cap on the adapted mean. Rods: threshold matching (Ferwerda et al. 1996) against the display's cone
// threshold. Both have physiological floors, so there is no gain without limit: an unlit place stays black.
SG void eyeUpdate(float* s,float meanLog2,float sp,float dt) {
    const float Gp=fmaxf(EYE_CD_PER_UNIT*exp2f(meanLog2),1e-9f);
    const float ratio=clampf(sp==sp && sp>0.f?sp:2.5f,.3f,4.f), Gs=fmaxf(ratio*Gp,1e-9f);
    const bool fresh=!(s[5]>0.f) || !(s[6]>0.f) || !(s[7]>0.f) || !(s[8]>0.f) || !(s[11]>.5f);
    float Ac=fresh?Gp:s[5], Ar=fresh?Gs:s[6];
    const float bc=2e6f/(2e6f+Gp), br=.04f/(.04f+Gs);
    float Bc=fresh?bc:s[7], Br=fresh?br:s[8];
    const float kc=1.f-expf(-dt/.08f), kr=1.f-expf(-dt/.15f);
    Ac=expf(logf(Ac)+(logf(Gp)-logf(Ac))*kc);
    Ar=expf(logf(Ar)+(logf(Gs)-logf(Ar))*kr);
    Bc=bc+(Bc-bc)*expf(-dt*(1.f+Gp/2e6f)/110.f);
    Br=br+(Br-br)*expf(-dt*(1.f+Gs/.04f)/400.f);
    const float rc=Bc/(2e6f/(2e6f+Ac)), rr=Br/(.04f/(.04f+Ar));
    // Cones: adapted mean m = Ac sigma_d / sigma(Ac) / white, softly capped.
    const float sigmaD=eyeSigmaCone(EYE_DISPLAY_ADAPT), gain=sigmaD/eyeSigmaCone(Ac)/EYE_DISPLAY_WHITE;
    const float m=Ac*gain, q=m/EYE_MEAN_CAP, cap=1.f/sqrtf(sqrtf(1.f+q*q*q*q));
    const float spScale=gain*cap*rc*EYE_CD_PER_UNIT;
    const float td=eyeTviCone(log10f(EYE_DISPLAY_ADAPT));
    const float ssScale=powf(10.f,td-eyeTviRod(log10f(Ar)))*rr*(EYE_CD_PER_UNIT/EYE_DISPLAY_WHITE);
    const float x=eyePhotopicShare(log10f(Ac));
    s[0]=x*spScale+(1.f-x)*ratio*ssScale; s[3]=ssScale; s[4]=x; s[5]=Ac; s[6]=Ar; s[7]=Bc; s[8]=Br; s[9]=spScale;
    s[10]=ratio; s[11]=1.f;
}
// The stray light of the human eye (veiling glare, sr^-1 for theta in degrees, .1 to 100 degrees): the CIE general
// disability glare equation (CIE 135/1999, Vos & van den Berg) for a 25-year-old with pigmentation factor .5:
// L_veil / E = 10/theta^3 + (5/theta^2 + .1 p / theta)(1 + (age/62.5)^4) + .0025 p.
SG float eyeGlarePsf(float thetaDeg) {
    const float t=clampf(thetaDeg,.1f,100.f), p=.5f, ageTerm=1.f+powf(25.f/62.5f,4.f);
    return 10.f/(t*t*t)+(5.f/(t*t)+.1f*p/t)*ageTerm+.0025f*p;
}
// Share of the light of a source that the glare PSF scatters into the annulus a glare pyramid level stands for: level k
// has pixels of 2^(k+1) display pixels (degPerPx degrees each) and covers [size/sqrt2, size*sqrt2] (the last level out
// to 100 degrees); light within ~1.4 pixels stays in the pixel. Integral of psf 2 pi sin(theta) dtheta. Sum ~.3: a young
// eye scatters ~30% of the light beyond a tenth of a degree.
SG void eyeGlareWeights(float degPerPx,float* eta) {
    for(int k=0;k<EYE_GLARE_LEVELS;++k) {
        const float size=degPerPx*float(2<<k);
        const float lo=fminf(size*.70710678f,100.f), hi=k==EYE_GLARE_LEVELS-1?100.f:fminf(size*1.41421356f,100.f);
        float sum=0.f;
        if(hi>lo) {
            const int n=48;
            const float a=logf(lo), du=(logf(hi)-a)/n;
            for(int i=0;i<n;++i) {
                const float t=expf(a+(i+.5f)*du), r=t*(PI/180.f);
                sum+=eyeGlarePsf(t)*2.f*PI*sinf(r)*r*du;
            }
        }
        eta[k]=sum;
    }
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
