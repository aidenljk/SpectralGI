#pragma once
#include "../optics.cuh"
#include "../dome.cuh"

// A short exposure for the photographed Moon. This is a display transform,
// never a light source. In particular the amount of light reflected off a
// lake, a spectral EXR and the incident-light meter cannot depend on it.
namespace lunar {
struct Print {
    V axis;
    float radius, margin;
    float reference, target;
    int x0,y0,x1,y1;
};
// Ease only the display curve across the surrounding sky, beyond
// all physical support for the beam. Keep the light cone unchanged.
constexpr float halo=1.6f;
#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
inline Print frame(const float* c,int w,int h,graphics::Mask stages,float spread=0.f,bool reflection=false) {
    const unsigned flags=unsigned(c[C_FEATURES]);
    const unsigned phase=(flags>>MOON_SHIFT)&7;
    // A Sky program edits the dome, independently of the direct beam.
    // A custom key, spectrum or display still owns its own highlights.
    constexpr auto custom=graphics::bit(graphics::Key)|
        graphics::bit(graphics::Illuminant)|graphics::bit(graphics::Sensor)|graphics::bit(graphics::Post);
    if(!(flags&LUNAR_PROFILE) || !(flags&SKY_MODEL) || phase==4 || c[C_SUN+1]>=0.f ||
       !(c[C_MOON]>0.f) || !(c[C_ROLLOFF]>0.f) || !(c[12]>0.f && c[13]>0.f) ||
       c[C_UNDERWATER]>=.5f || (stages&custom)) return {};
    Print p{};
    p.axis=-unit(read3(c+C_SUN));
    if(reflection) p.axis.y=-p.axis.y;
    const float om=aperture(c[C_MOON_OM]);
    p.radius=sqrtf(2.f*om);
    const float tx=c[12]*c[13],ty=c[12];
    const float z=reflection?fmaxf(.01f,dot3(p.axis,read3(c+3))):dot3(p.axis,read3(c+3));
    if(z<=0.f && !reflection) return {};
    // A real aperture spreads rays from infinity over the sensor. Extend
    // only the support of the exposure adjustment, never the light cone
    // or the topography. A fully defocused patch has no resolvable disc.
    if(!(spread>=0.f && spread<=8.f*p.radius)) return {};
    // Conservative screen bounds of the sphere around the unit direction,
    // with a three-pixel pad for lens jitter and the reconstruction filter.
    const float dx=dot3(p.axis,read3(c+6))/z,dy=dot3(p.axis,read3(c+9))/z;
    const float support=(1.f+halo)*p.radius;
    const float span=support/fmaxf(.000001f,z-support)+spread;
    auto edge=[](float pos,float tangent,float span,int n,int sign) {
        const float x=.5f*n*(1.f+(pos+sign*span*(1.f+fabsf(pos)))/tangent);
        return int(clampf(x+sign*3.f,0.f,float(n)));
    };
    p.x0=edge(dx,tx,span,w,-1); p.x1=edge(dx,tx,span,w,1);
    p.y0=edge(dy,ty,span,h,-1); p.y1=edge(dy,ty,span,h,1);
    if(!reflection && (p.x0>=p.x1 || p.y0>=p.y1)) return {};
    p.margin=2.f*(tx/w+ty/h)+spread;
    // Profiles integrate to unity on a cone. Refer to its illuminated
    // area, or crescents will overexpose by up to almost three stops.
    // The reference uses clear, dry air. Actual extinction, weather,
    // artistic light strength and the sampled lunar topography survive.
    const float lit=.5f+.5f*cosf(phase*(PI*.25f));
    const float power=1.f-.2125f*float(phase<=4?phase:8-phase);
    // Smooth fit to clear air in the renderer (14 elevations, turbidity
    // 2.2). A small floor keeps the disc fading out as it sets. This is
    // only a reference for choosing the exposure, not a second extinction.
    const float h2=p.axis.y*p.axis.y;
    const float clear=.018f+.982f*h2/(h2+.034f);
    p.reference=.019f*power*clear/(2.f*PI*om*lit);
    if(spread>p.radius) p.reference*=p.radius*p.radius/(spread*spread);
    // Blend by angular framing, independent of output/transport resolution.
    // Keep an unresolved disc luminous. By 1/25 of the picture height a
    // resolved disc needs a short enough exposure for the highlands and
    // maria to remain below the display shoulder. The rippled image has a
    // different footprint: preserve its independently calibrated highlight.
    const float size=45.f*p.radius/(ty*z);
    const float area=size*size;
    p.target=reflection ? .60f+3.4f/(1.f+area)
                        : .55f+3.45f/(1.f+4.f*area*area*area);
    return p;
}
#endif
SG bool inFrame(const Print& p,int x,int y) {
    return x>=p.x0 && x<p.x1 && y>=p.y0 && y<p.y1;
}
SG float weight(const Print& p,V d) {
    const V dp=d-p.axis;
    const float width=halo*p.radius;
    const float edge=sqrtf(dot3(dp,dp))-(p.radius+p.margin);
    if(edge<=0.f) return 1.f;
    if(!(edge<width)) return 0.f;
    const float t=1.f-edge/width;
    return t*t*(3.f-2.f*t);
}
SG bool visible(const Print& p,V d) {
    return weight(p,d)>0.f;
}
// Apply the same gain to all three channels. Develop the soft halo at
// an intermediate exposure. The floor retains dim sky in mixed pixels.
SG V bracket(const Print& p,V c,float gain,float amount,float recovered,bool glow,float mask=1.f) {
    const float mean=gain*p.reference, y=luminance(c)*gain;
    if(!(mean>p.target && y>.065f && amount>0.f)) return c;
    float scale=p.target/mean;
    if(glow) scale*=2.5f;
    if(!(scale<1.f)) return c;
    if(amount<1.f) scale=powf(scale,amount);
    scale=fminf(1.f,recovered*scale);
    // Reserve a soft toe for light already present in a bright
    // cloud. The bounded offset keeps surface relief visible.
    const float v=y-.065f;
    // Even on a reconstruction-limited texel this offset is added *before*
    // bloom. Spending another full midtone here washes out the recovered
    // lunar relief. Leave the smooth low-light response intact.
    const float knee=.16f;
    const float reserve=.065f+knee*(v/(v+knee));
    return c*((1.f-mask)+mask*(scale+(1.f-scale)*(reserve/y)));
}

// Do not erase a tiny or rough reflection by exposing the whole lake
// for the brightest crater. The shoulder engages only on the measured
// glint share. Never attenuate more than the matching unreflected disc.
SG V reflection(const Print& p,V c,float gain,float amount,float fraction,bool glow) {
    const float mean=gain*p.reference;
    if(!(mean>p.target && fraction>0.f && amount>0.f)) return c;
    fraction=fminf(fraction,1.f);
    const float y=luminance(c)*gain*fraction;
    if(!(y>.065f)) return c;
    const float base=p.target/mean;
    // A square-root shoulder keeps variation across wave crests.
    const float k=32.f*(y-.065f)/p.target;
    float scale=fmaxf(base,1.f/sqrtf(1.f+k));
    if(glow) scale*=2.5f;
    if(!(scale<1.f)) return c;
    if(amount<1.f) scale=powf(scale,amount);
    return c*(1.f-fraction*(1.f-scale)*(1.f-.065f/y));
}
} // namespace lunar
