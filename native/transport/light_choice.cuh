#pragma once
// Allocation among light families in the camera walk. The selection is
// a function of a cell id. Reverse MIS can recover it without caching a
// point, normal, sampled visibility or PDF vector on the branch stack.
struct LightPick { int sun, emitters, env; float pSun, pEmitters, pEnv; };

namespace localLight {
// The live grid has no visibility pilot. Its potential is independent
// of the camera exposure and is computed once per grid update. Preserve
// the ratio of sky to direct light, including scenes with no sun.
SG LightPick interactive(LightPick s,float potential,float daylight) {
    if(!(potential>0.f) || !s.emitters || s.pEmitters>=1.f || !(s.sun || s.env)) return s;
    const float fraction=potential/(potential+.035f+4.f*daylight);
    const float scale=1.f-(.91f-s.pEmitters)*fraction/(1.f-s.pEmitters);
    s.pSun*=scale;
    s.pEnv*=scale;
    s.pEmitters=1.f-s.pSun-s.pEnv;
    return s;
}

SG LightPick choose(LightPick s,LightPower p) {
    // Bias noisy visibility estimates towards angular coverage, particularly
    // at a window boundary. Keep a floor on every represented family.
    const float key=s.sun?sqrtf(p.key):0.f;
    const float sky=s.env?sqrtf(p.sky):0.f;
    const float lamp=sqrtf(p.lamps);
    const float outside=key+sky;
    float share;
    if(outside>1.e-5f) share=lamp/(lamp+outside);
    else if(lamp>0.f) share=1.f;
    else share=p.potential>0.f?.67f:.35f;
    const float keyPart=!s.sun?0.f:!s.env?1.f:
        (outside>1.e-5f?.20f+.60f*key/outside:.5f);
    // Reduce reliance on the pilot below the lighting of a dim exterior.
    const float r=outside*(1.f/1.70f);
    const float floor=.06f+(.39f-.06f)/(1.f+r*r*r*r);
    s.pEmitters=floor+(.925f-floor)*share;
    s.pSun=(1.f-s.pEmitters)*keyPart;
    s.pEnv=(1.f-s.pEmitters)*(1.f-keyPart);
    return s;
}
} // namespace localLight

SG LightPick vertexLights(LightPick base,int cell) {
#ifndef SPECTRALGI_PACKET
    if(params.lightPower && cell>=0 && base.emitters && (base.sun || base.env))
        return localLight::choose(base,params.lightPower[cell]);
#else
    if(params.lightPower && cell>=0 && base.emitters && !(params.flags&REFERENCE)
       && !graphics::active(params.shaders,graphics::LightMix)) {
        const float daylight=.005f+skyDaylight()*4.f+envTotal();
        return localLight::interactive(base,params.lightPower[cell].potential,daylight);
    }
#endif
    return base;
}
