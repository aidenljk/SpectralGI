#pragma once
// Pilot samples for choosing between distant and finite sources in the
// camera walk. Run once per grid build, after the ordinary light tables.
// No pilot estimates radiance for a pixel. A poor prediction can only
// change how many samples each strategy receives.
namespace localLight {
constexpr int points=LIGHT_PROBE_SAMPLES;
static_assert(points==8,"one jittered sample per octant");

SG V probePoint(V centre,float size,int i,unsigned& seed) {
    V octant=vec(i&1?.25f:-.25f,i&2?.25f:-.25f,i&4?.25f:-.25f);
    const float x=random01(seed),y=random01(seed),z=random01(seed);
    return centre+(octant+(vec(x,y,z)-gray(.5f))*.42f)*size;
}
SG V domeDirection(float u,unsigned& seed) {
    const float a=random01(seed),b=random01(seed);
    float pdf;
    return envSampleDirection(u,a,b,pdf);
}
// Estimate the integral of incident radiance over angle. Distance
// softening bounds an accidental near coincidence inside a light cell.
// This proxy is used only for allocation, never for evaluating a path.
SG float lampDirection(const LightSlot* slots,V p,float floor2,float u,unsigned& seed,V& d,float& limit) {
    if(slots[0].index==0xffffffffu) return 0.f;
    float probability;
    int i=sampleLocalLight(slots,u,seed,probability);
    if(i<0 || !(probability>0.f)) return 0.f;
    const Emitter& e=params.emitters[i];
    V y,ny;
    const float r=random01(seed),s=random01(seed),t=random01(seed);
    emitterPoint(e,r,s,t,y,ny);
    const V delta=y-p;
    const float d2=dot3(delta,delta);
    if(!(d2>1.e-6f)) return 0.f;
    const float dist=sqrtf(d2);
    d=delta*(1.f/dist);
    limit=dist-.0005f;
    const float projected=fmaxf(0.f,-dot3(ny,d));
    return e.info.w*projected/(probability*fmaxf(d2,floor2));
}

SG LightPower probe(V centre,float size,int cell,const LightSlot* slots) {
    unsigned seed=hash32(unsigned(cell)^0xaea720fdu);
    const KeyLight key=keyLight();
    const float sky=envTotal();
    LightPower result{};
    // One trace site. Rotate the order of octants independently of
    // the strata used to draw sky directions and local light faces.
    const int shift=int(seed&7);
    #pragma unroll 1
    for(int j=0;j<3*points;++j) {
        const int source=j/points,i=j%points;
        const V p=probePoint(centre,size,(i+shift)&7,seed);
        const float u=fminf(.99999994f,(i+random01(seed))*(1.f/points));
        V d=key.dir;
        float limit=1.e19f,w=luminance(key.E);
        if(source==1) {
            w=sky;
            d=domeDirection(u,seed);
        } else if(source==2) {
            w=lampDirection(slots,p,.015625f*size*size,u,seed,d,limit);
            result.potential+=w;
        }
        if(!(w>1.e-8f)) continue;
        if(trace(p,d,limit,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT,255u).t>=0.f) continue;
        if(source==0) result.key+=w;
        else if(source==1) result.sky+=w;
        else result.lamps+=w;
    }
    // Only ratios are used. All source families have the same sample count.
    return result;
}
} // namespace localLight
