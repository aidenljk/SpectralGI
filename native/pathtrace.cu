#include <optix.h>
#include <optix_device.h>
#include "bsdf.cuh"

extern "C" { __constant__ Params params; }
// SUN_ONLY: analytic optics tests. REFERENCE: progressive unbiased accumulation.
// NO_NEE: emitters and sky reached by BSDF sampling only (MIS consistency test).
constexpr int GI=1, CAUSTICS=2, DISPERSION=4, DENOISE=8, SUN_ONLY=16, REFERENCE=32, NO_NEE=64;
constexpr float FAR_RAY=320.f;
constexpr float PHOTON_SPAN=36.f;
constexpr float SHADOW_GAP=.025f;
constexpr float ALBEDO_CAP=.90f;
constexpr float SUN_COS=.99998895f, MOON_COS=.99998970f;   // 0.27 / 0.26 degree angular radius
constexpr float FILM_IOR=1.45f;

// Camera block layout written by CameraFrame.java.
constexpr int C_SUN=14, C_DAYLIGHT=17, C_TIME=18, C_UNDERWATER=19, C_SKY=20, C_RADIUS=23,
              C_MOON=24, C_RAIN=25, C_EV=26, C_MANUAL=27, C_AMBIENT=28, C_HDRI_GAIN=29, C_HDRI_TURN=30,
              C_HAZE=31;

struct Hit { float t; unsigned primitive,instance,uv; };
// ng: geometric normal by winding. ns: shading normal on the same side. albedo is the
// diffuse colour for opaque surfaces and the transmission filter for thin films.
struct Surface {
    V point,ng,ns,albedo,f0,emission,center;
    float alpha,translucency,coverage,area;
    unsigned material;
};
SG Hit trace(V o,V d,float limit=FAR_RAY,unsigned flags=OPTIX_RAY_FLAG_NONE) {
    unsigned t=__float_as_uint(-1.f),prim=0,inst=0,uv=0;
    if(params.scene) optixTrace(params.scene,o,d,.00015f,limit,0.f,255,flags,0,1,0,t,prim,inst,uv);
    return {__uint_as_float(t),prim,inst,uv};
}
extern "C" __global__ void __miss__trace() { optixSetPayload_0(__float_as_uint(-1.f)); }
extern "C" __global__ void __closesthit__trace() {
    float2 b=optixGetTriangleBarycentrics();
    optixSetPayload_0(__float_as_uint(optixGetRayTmax()));
    optixSetPayload_1(optixGetPrimitiveIndex());
    optixSetPayload_2(optixGetInstanceId());
    optixSetPayload_3(__float2uint_rn(sat(b.x)*65535.f) |
                     (__float2uint_rn(sat(b.y)*65535.f)<<16));
}
SG int atlasIndex(float u,float v) {
    int x=min(params.atlasWidth-1,max(0,int(u*params.atlasWidth)));
    int y=min(params.atlasHeight-1,max(0,int(v*params.atlasHeight)));
    return y*params.atlasWidth+x;
}
SG unsigned texel(float u,float v) {
    if(!params.atlas || params.atlasWidth<=0) return 0xffffffffu;
    return reinterpret_cast<const unsigned*>(params.atlas)[atlasIndex(u,v)];
}
SG void quadUv(const Quad& q,unsigned tri,float b,float c,float& u,float& v) {
    const Vertex &a=q.v[0], &p=q.v[1+tri], &w=q.v[2+tri];
    u=a.u+b*(p.u-a.u)+c*(w.u-a.u);
    v=a.v+b*(p.v-a.v)+c*(w.v-a.v);
}
SG unsigned textureAt(const Quad& q,unsigned tri,float b,float c) {
    float u,v; quadUv(q,tri,b,c,u,v);
    return texel(u,v);
}
SG bool maskedEmitter(unsigned m) { return kind(m)==5 && ((m>>16)&1u); }
extern "C" __global__ void __anyhit__trace() {
    unsigned i=optixGetPrimitiveIndex();
    const Quad& q=params.sections[optixGetInstanceId()][i>>1];
    if(kind(q.material)!=4 && !maskedEmitter(q.material)) return;
    float2 b=optixGetTriangleBarycentrics();
    if((textureAt(q,i&1,b.x,b.y)>>24)<96) optixIgnoreIntersection();
}
// Emissive materials: bits 8..15 = radiance scale in quarter units, bit 16 = only the
// bright texels emit (torch flames, lantern glass) instead of the whole sprite.
SG float emissionScale(unsigned m) { float s=((m>>8)&255u)*.25f; return s>0.f?s:5.f; }
SG float emissionMask(V srgb,bool masked) {
    if(!masked) return 1.f;
    float t=sat((maximum(srgb)-.55f)*(1.f/.3f));
    return t*t*(3.f-2.f*t);
}
// LabPBR specular texel -> BSDF parameters. Default (no atlas): rough dielectric.
SG void decodeSpec(unsigned s,V albedo,V& diffuse,V& f0,float& alpha,float& translucency) {
    float rough=1.f-(s&255u)*(1.f/255.f);
    alpha=fmaxf(rough,.045f); alpha*=alpha;
    int g=(s>>8)&255, b=(s>>16)&255;
    if(g<230) { f0=gray(g*(1.f/255.f)); diffuse=albedo; }
    else { f0=g<=237?labMetal(g):albedo; diffuse=gray(0.f); }
    translucency=b>=65?.5f*(b-65)*(1.f/190.f):0.f;
}
SG Surface unpack(Hit h,V origin,V dir) {
    const Quad& q=params.sections[h.instance][h.primitive>>1];
    unsigned tri=h.primitive&1, m=q.material, k=kind(m);
    const Vertex &a=q.v[0],&b=q.v[1+tri],&c=q.v[2+tri];
    float v=(h.uv&65535u)*(1.f/65535.f),w=(h.uv>>16)*(1.f/65535.f);
    V e1=position(b)-position(a), e2=position(c)-position(a);
    V n=unit(cross3(e1,e2));
    Surface s{};
    s.point=origin+dir*h.t; s.ng=n; s.ns=n; s.material=m;
    s.albedo=gray(1.f); s.f0=gray(.04f); s.alpha=.25f; s.center=s.point;
    if(k==3 || k==6) return s;
    float u,t;
    quadUv(q,tri,v,w,u,t);
    unsigned tex=texel(u,t);
    V tint=rgbaVertex(a.rgba)*(1.f-v-w)+rgbaVertex(b.rgba)*v+rgbaVertex(c.rgba)*w;
    V srgb=rgbaVertex(tex)*tint;
    V albedo=linear(srgb);
    float texAlpha=(tex>>24)*(1.f/255.f);
    if(k==7) {
        // Vanilla alpha blending of a constant-alpha sprite, read as a thin colour filter.
        s.albedo=mix3(gray(1.f),albedo,texAlpha);
        return s;
    }
    if(k==1 || k==2) {
        // Glass frame/streak texels (alpha 255) are an opaque film; stained glass
        // interiors (alpha ~0.4-0.64) stay dielectric and tint by absorption instead.
        s.coverage=sat((texAlpha-.7f)*(1.f/.3f));
        if(s.coverage<=0.f) return s;
    }
    if(k==5) {
        s.emission=albedo*(emissionScale(m)*emissionMask(srgb,maskedEmitter(m)));
        V local=position(a)+e1*v+e2*w;
        V mid=(position(q.v[0])+position(q.v[1])+position(q.v[2])+position(q.v[3]))*.25f;
        s.center=s.point+mid-local;
        V area=cross3(position(q.v[1])-position(q.v[0]),position(q.v[3])-position(q.v[0]));
        s.area=sqrtf(dot3(area,area));
    }
    albedo=vec(fminf(albedo.x,ALBEDO_CAP),fminf(albedo.y,ALBEDO_CAP),fminf(albedo.z,ALBEDO_CAP));
    int at=atlasIndex(u,t);
    unsigned spec=params.specAtlas?params.specAtlas[at]:0x00000a28u;
    decodeSpec(spec,albedo,s.albedo,s.f0,s.alpha,s.translucency);
    if(params.normalAtlas) {
        unsigned nt=params.normalAtlas[at];
        float x=(nt&255u)*(2.f/255.f)-1.f, y=((nt>>8)&255u)*(2.f/255.f)-1.f;
        s.albedo=s.albedo*(((nt>>16)&255u)*(1.f/255.f));   // material AO
        if(fabsf(x)+fabsf(y)>.02f) {
            // Tangent frame from the quad UVs; LabPBR normals are DirectX (+y = +v, image down).
            float du1=b.u-a.u,dv1=b.v-a.v,du2=c.u-a.u,dv2=c.v-a.v, det=du1*dv2-du2*dv1;
            if(fabsf(det)>1e-12f) {
                V T=(e1*dv2-e2*dv1)*(1.f/det), B=(e2*du1-e1*du2)*(1.f/det);
                T=unit(T-n*dot3(n,T));
                V Bo=cross3(n,T);
                if(dot3(Bo,B)<0.f) Bo=-Bo;
                s.ns=unit(T*x+Bo*y+n*sqrtf(sat(1.f-x*x-y*y)));
            }
        }
    }
    return s;
}
SG unsigned materialOf(Hit h) { return params.sections[h.instance][h.primitive>>1].material; }
SG V cameraOrigin() { return read3(params.camera); }
SG V sun() { return unit(read3(params.camera+C_SUN)); }
SG float daylight() { return sat(params.camera[C_DAYLIGHT]); }

// ---------------------------------------------------------------- Sky and key light
// Kasten-Young air mass reddens the sun near the horizon (Rayleigh-dominated optical depth).
SG V sunTransmittance(float y) {
    float c=sat(y), zenith=acosf(c)*(180.f/PI);
    float m=1.f/(c+.50572f*powf(fmaxf(96.07995f-zenith,.1f),-1.6364f));
    float k=fmaxf(m-1.f,0.f);
    return vec(expf(-.032f*k),expf(-.075f*k),expf(-.17f*k));
}
SG V sunIrradiance() { return vec(4.5f,4.2f,3.8f)*sunTransmittance(sun().y)*daylight(); }
SG V moonIrradiance() { return vec(.70f,.82f,1.10f)*(.022f*params.camera[C_MOON]); }
// The sun (or the moon at night) is a small cone light: E = perpendicular irradiance,
// radiance E/solid over the cone. `bend` is the air-side direction when the cone was
// refracted into water through a flat surface (zero otherwise).
struct KeyLight { V dir,E,bend; float cosMax,solid; bool sun; };
SG KeyLight keyLight() {
    V s=sun();
    if(s.y>0.f) return {s,sunIrradiance(),gray(0.f),SUN_COS,2.f*PI*(1.f-SUN_COS),true};
    return {-s,moonIrradiance(),gray(0.f),MOON_COS,2.f*PI*(1.f-MOON_COS),false};
}
// Inside water, the cone enters through a flat surface: refracted direction, Fresnel
// transmission and beam compression E_w = E (1-F) cos(i)/cos(t); radiance gains n^2.
SG KeyLight keyLightIn(Media media) {
    KeyLight k=keyLight();
    if(kind(media.current)!=3) return k;
    float ci=k.dir.y;
    if(ci<=.001f) { k.E=gray(0.f); return k; }
    const float n=1.3335f, eta=1.f/n;
    float ct=sqrtf(fmaxf(0.f,1.f-eta*eta*(1.f-ci*ci)));
    Interface f=solveInterface(-k.dir,vec(0,1,0),1.f,n);
    k.bend=k.dir;
    k.dir=unit(vec(k.dir.x*eta,ct,k.dir.z*eta));
    k.E=k.E*((1.f-f.fresnel)*ci/ct);
    k.solid*=ci/(n*n*ct);
    k.cosMax=1.f-k.solid*(.5f/PI);
    return k;
}
SG V nightSky(V d) {
    float up=sat(d.y), rain=sat(params.camera[C_RAIN]);
    V base=vec(.0030f,.0042f,.0080f)*((.35f+.65f*sqrtf(up))*(1.f-.6f*rain));
    float mu=sat(dot3(d,-sun()));
    V halo=vec(.60f,.70f,.90f)*(params.camera[C_MOON]*(.004f*powf(mu,12.f)+.02f*powf(mu,180.f)));
    return (base+halo)*(1.f-daylight());
}
SG V daySky(V d) {
    float day=daylight(), altitude=sat(d.y);
    V world=read3(params.camera+C_SKY);
    if(maximum(world)<.0001f) world=vec(.34f,.54f,.92f);
    V s=sun(), T=sunTransmittance(fmaxf(s.y,0.f));
    // Sunset glow: the horizon toward the sun takes the sun's transmitted colour.
    float flat=sat(.5f+.5f*(d.x*s.x+d.z*s.z)*rsqrtf(fmaxf(1e-6f,(d.x*d.x+d.z*d.z)*(s.x*s.x+s.z*s.z))));
    float glow=(1.f-sat(s.y*3.f))*flat*flat*powf(1.f-altitude,3.f);
    V horizon=mix3(vec(.66f,.76f,.92f),T*(1.f/fmaxf(T.x,1e-3f))*.95f,glow);
    V base=mix3(horizon,world*.90f+gray(.10f),sqrtf(altitude));
    if(d.y<0.f) base=base*mix3(gray(1.f),gray(.35f),sat(-d.y*4.f)).x;
    V radiance=base*(.030f+.94f*day);
    float mu=sat(dot3(d,s));
    if(d.y>-.015f && day>0.f)
        radiance=radiance+vec(1.f,.83f,.62f)*T*((.12f*powf(mu,52.f)+.025f*powf(mu,6.f))*day);
    float rain=sat(params.camera[C_RAIN]);
    return mix3(radiance,gray(luminance(radiance)),.7f*rain);
}
SG V hdriLookup(V d) {
    float u=atan2f(d.z,d.x)*(.5f/PI)+params.camera[C_HDRI_TURN]*(.5f/PI);
    u-=floorf(u);
    float v=acosf(clampf(d.y,-1.f,1.f))*(1.f/PI);
    int w=params.hdriWidth,h=params.hdriHeight;
    float x=u*w-.5f,y=fminf(fmaxf(v*h-.5f,0.f),h-1.f);
    int x0=__float2int_rd(x),y0=min(h-1,__float2int_rd(y)),y1=min(h-1,y0+1);
    float fx=x-x0,fy=y-y0;
    int xa=(x0%w+w)%w,xb=(xa+1)%w;
    const F4* t=params.hdri;
    V top=mix3(color3(t[y0*w+xa]),color3(t[y0*w+xb]),fx);
    V bottom=mix3(color3(t[y1*w+xa]),color3(t[y1*w+xb]),fx);
    return mix3(top,bottom,fy);
}
// Diffuse sky only; the key light cone is added separately (keyRadiance).
SG V skyRadiance(V d) {
    V radiance=nightSky(d);
    if(params.hdri) return radiance+hdriLookup(d)*(params.camera[C_HDRI_GAIN]*(.030f+.94f*daylight()));
    return radiance+daySky(d);
}
SG V keyRadiance(const KeyLight& k,V d) {
    if(dot3(d,k.dir)<k.cosMax || (k.sun && d.y<-.015f)) return gray(0.f);
    return k.E*(1.f/k.solid);
}
SG V sampleCone(V axis,float cosMax,unsigned& seed) {
    float c=1.f-random01(seed)*(1.f-cosMax), s=sqrtf(fmaxf(0.f,1.f-c*c)), phi=2.f*PI*random01(seed), sp,cp;
    sincosf(phi,&sp,&cp);
    Frame f=frameOf(axis);
    return toWorld(f,vec(s*cp,s*sp,c));
}

// -------------------------------------------------- Importance-sampled environment
SG V envDirection(float u,float v) {
    float st,ct,sp,cp;
    sincosf(PI*v,&st,&ct);
    sincosf(2.f*PI*u,&sp,&cp);
    return vec(st*cp,ct,st*sp);
}
SG int envIndex(V d) {
    float u=atan2f(d.z,d.x)*(.5f/PI);
    u-=floorf(u);
    float v=acosf(clampf(d.y,-1.f,1.f))*(1.f/PI);
    return min(ENV_H-1,int(v*ENV_H))*ENV_W+min(ENV_W-1,int(u*ENV_W));
}
SG float envTotal() { return params.envCdf?params.envCdf[ENV_W*ENV_H+2*ENV_H]:0.f; }
SG V envRadiance(V d) { return params.env?color3(params.env[envIndex(d)]):skyRadiance(d); }
SG float envPdf(V d) {
    float total=envTotal(), s=sqrtf(fmaxf(0.f,1.f-d.y*d.y));
    if(total<=0.f || s<1e-4f) return 0.f;
    return params.env[envIndex(d)].w/total*(ENV_W*ENV_H/(2.f*PI*PI))/s;
}
SG int upperBound(const float* cdf,int n,float target) {
    int lo=0,hi=n-1;
    while(lo<hi) { int mid=(lo+hi)>>1; if(cdf[mid]>target) hi=mid; else lo=mid+1; }
    return lo;
}
SG bool sampleEnv(unsigned& seed,V& dir,V& radiance,float& pdf) {
    float total=envTotal();
    if(total<=0.f) return false;
    const float* cdf=params.envCdf;
    int y=upperBound(cdf+ENV_W*ENV_H+ENV_H,ENV_H,random01(seed)*total);
    int x=upperBound(cdf+y*ENV_W,ENV_W,random01(seed)*cdf[ENV_W*ENV_H+y]);
    float v=(y+random01(seed))*(1.f/ENV_H);
    dir=envDirection((x+random01(seed))*(1.f/ENV_W),v);
    F4 e=params.env[y*ENV_W+x];
    float s=sinf(PI*v);
    if(e.w<=0.f || s<1e-4f) return false;
    radiance=color3(e);
    pdf=e.w/total*(ENV_W*ENV_H/(2.f*PI*PI))/s;
    return true;
}
extern "C" __global__ void __raygen__envBake() {
    uint3 id=optixGetLaunchIndex();
    V sum=gray(0.f);
    for(int j=0;j<2;++j) for(int i=0;i<2;++i)
        sum=sum+skyRadiance(envDirection((id.x+.25f+.5f*i)*(1.f/ENV_W),(id.y+.25f+.5f*j)*(1.f/ENV_H)));
    sum=sum*.25f;
    float s=sinf(PI*(id.y+.5f)*(1.f/ENV_H));
    params.env[id.y*ENV_W+id.x]=four(sum,luminance(sum)*s+1e-9f);
}
extern "C" __global__ void __raygen__envRows() {
    int y=optixGetLaunchIndex().x;
    float sum=0.f;
    for(int x=0;x<ENV_W;++x) { sum+=params.env[y*ENV_W+x].w; params.envCdf[y*ENV_W+x]=sum; }
    params.envCdf[ENV_W*ENV_H+y]=sum;
}
extern "C" __global__ void __raygen__envMarginal() {
    float sum=0.f;
    for(int y=0;y<ENV_H;++y) { sum+=params.envCdf[ENV_W*ENV_H+y]; params.envCdf[ENV_W*ENV_H+ENV_H+y]=sum; }
    params.envCdf[ENV_W*ENV_H+2*ENV_H]=sum;
}

// ------------------------------------------------------------------- Area lights
SG V emitterCenter(const Emitter& e) { return color3(e.corner)+(color3(e.edgeU)+color3(e.edgeV))*.5f; }
// Emitted radiance at parametric (a,b) on the face, identical to what a camera hit sees.
SG V emitterRadiance(const Emitter& e,float a,float b) {
    unsigned t=texel(e.edgeU.w+e.uv.x*a+e.uv.z*b,e.edgeV.w+e.uv.y*a+e.uv.w*b);
    if((t>>24)<96) return gray(0.f);
    V srgb=rgbaVertex(t)*rgbaVertex(__float_as_uint(e.info.z));
    return linear(srgb)*(e.info.x*emissionMask(srgb,e.info.y>.5f));
}
SG int lightCellOf(V p) {
    int x=__float2int_rd(p.x*(1.f/LIGHT_CELL))-params.lightOrigin[0];
    int y=__float2int_rd(p.y*(1.f/LIGHT_CELL))-params.lightOrigin[1];
    int z=__float2int_rd(p.z*(1.f/LIGHT_CELL))-params.lightOrigin[2];
    if(!params.lightCells || unsigned(x)>=LIGHT_GRID || unsigned(y)>=LIGHT_GRID || unsigned(z)>=LIGHT_GRID) return -1;
    return (z*LIGHT_GRID+y)*LIGHT_GRID+x;
}
// Each grid cell keeps the LIGHT_SLOTS emitters with the largest power / distance^2
// from its centre (cells entirely behind a one-sided face skip it). Emitters outside a
// cell's list are reached only by BSDF sampling there, which MIS accounts for exactly.
extern "C" __global__ void __raygen__lightGrid() {
    uint3 id=optixGetLaunchIndex();   // launched as LIGHT_GRID x LIGHT_GRID^2
    int x=id.x, y=id.y%LIGHT_GRID, z=id.y/LIGHT_GRID;
    int cell=(z*LIGHT_GRID+y)*LIGHT_GRID+x;
    V c=vec(params.lightOrigin[0]+x+.5f,params.lightOrigin[1]+y+.5f,params.lightOrigin[2]+z+.5f)*LIGHT_CELL;
    float weight[LIGHT_SLOTS]; unsigned index[LIGHT_SLOTS];
    int count=0;
    for(int i=0;i<params.emitterCount;++i) {
        const Emitter& e=params.emitters[i];
        V n=cross3(color3(e.edgeU),color3(e.edgeV)), d=c-emitterCenter(e);
        if(dot3(n,d)<-.5f*sqrtf(3.f)*LIGHT_CELL*sqrtf(dot3(n,n))) continue;
        float w=e.info.w/fmaxf(dot3(d,d),LIGHT_CELL);
        if(!(w>0.f)) continue;
        if(count<LIGHT_SLOTS) { weight[count]=w; index[count++]=i; continue; }
        int low=0;
        for(int k=1;k<LIGHT_SLOTS;++k) if(weight[k]<weight[low]) low=k;
        if(w>weight[low]) { weight[low]=w; index[low]=i; }
    }
    float total=0.f;
    for(int k=0;k<count;++k) total+=weight[k];
    LightSlot* out=const_cast<LightSlot*>(params.lightCells)+cell*LIGHT_SLOTS;
    float sum=0.f;
    for(int k=0;k<LIGHT_SLOTS;++k) {
        if(k<count) { sum+=weight[k]; out[k]={index[k],k+1==count?1.f:sum/total}; }
        else out[k]={0xffffffffu,2.f};
    }
}
SG float slotProbability(const LightSlot* slots,int k) { return slots[k].cdf-(k?slots[k-1].cdf:0.f); }
// Light-sampling pdf (solid angle at p) of the emitter face hit at `hit`; 0 if the cell
// around p cannot select it.
SG float emitterPdf(int cell,V p,const Surface& hit,V dir) {
    if(cell<0 || hit.area<=0.f) return 0.f;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k) {
        V d=emitterCenter(params.emitters[slots[k].index])-hit.center;
        if(dot3(d,d)>1e-6f) continue;
        V delta=hit.point-p;
        float cosB=fabsf(dot3(hit.ng,dir));
        return cosB>0.f?slotProbability(slots,k)*dot3(delta,delta)/(hit.area*cosB):0.f;
    }
    return 0.f;
}
SG bool sampleEmitter(V p,unsigned& seed,V& dir,float& distance,V& radiance,float& pdf) {
    int cell=lightCellOf(p);
    if(cell<0) return false;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    float u=random01(seed);
    int k=0;
    while(k<LIGHT_SLOTS-1 && slots[k].cdf<=u) ++k;
    if(slots[k].index==0xffffffffu) return false;
    const Emitter& e=params.emitters[slots[k].index];
    float a=random01(seed),b=random01(seed);
    V eu=color3(e.edgeU),ev=color3(e.edgeV),n=cross3(eu,ev);
    float area=sqrtf(dot3(n,n));
    V delta=color3(e.corner)+eu*a+ev*b-p;
    float d2=dot3(delta,delta);
    if(d2<1e-6f || area<=0.f) return false;
    distance=sqrtf(d2);
    dir=delta*(1.f/distance);
    float cosB=-dot3(n,dir)/area;
    if(cosB<=0.f) return false;
    radiance=emitterRadiance(e,a,b);
    if(maximum(radiance)<=0.f) return false;
    pdf=slotProbability(slots,k)*d2/(area*cosB);
    return true;
}

SG V rayDirection(const float* cam,float px,float py) {
    float x=(2.f*px/params.width-1.f)*cam[12]*cam[13],y=(2.f*py/params.height-1.f)*cam[12];
    return unit(read3(cam+3)+read3(cam+6)*x+read3(cam+9)*y);
}

// ---------------------------------------------------------------- Photon caustics
// Photons are sampled uniformly across a HORIZONTAL square. Each one carries
// E_perpendicular * abs(sun.y) * squareArea / photonCount units of flux.
SG V footprintCenter() {
    V eye=cameraOrigin(), f=read3(params.camera+3);
    return vec(floorf(eye.x+f.x*9.f),eye.y,floorf(eye.z+f.z*9.f));
}
SG float photonCoverage(V p) {
    if(!(params.flags&CAUSTICS) || params.photonGrid<=0 || sun().y<=.025f) return 0.f;
    V s=sun(), c=footprintCenter(), onPlane=p+s*((c.y-p.y)/s.y)-c;
    return sat((.5f*PHOTON_SPAN-fmaxf(fabsf(onPlane.x),fabsf(onPlane.z))-1.f)*.5f);
}
struct Chart { int axis,face,layer,u,v; float fu,fv,projected; };
SG Chart chart(V p,V n) {
    V a=vec(fabsf(n.x),fabsf(n.y),fabsf(n.z));
    int axis=a.y>=a.x && a.y>=a.z?1:a.x>=a.z?0:2;
    V eye=cameraOrigin();
    float cell=params.photonCell, inv=1.f/cell;
    V coord=vec(p.x*inv-floorf(eye.x*inv),p.y*inv-floorf(eye.y*inv),p.z*inv-floorf(eye.z*inv));
    float u=component(coord,(axis+1)%3)-.5f,v=component(coord,(axis+2)%3)-.5f;
    int ix=__float2int_rd(u),iy=__float2int_rd(v);
    return {axis,axis*2+(component(n,axis)>0.f),__float2int_rd(component(coord,axis)+.5f),
            ix,iy,u-ix,v-iy,component(a,axis)};
}
SG unsigned cellKey(const Chart& c,int u,int v) {
    int x=c.layer+256,y=u+256,z=v+256;
    if(unsigned(x)>=512 || unsigned(y)>=512 || unsigned(z)>=512) return 0;
    return 1u+unsigned(x)+(unsigned(y)<<9)+(unsigned(z)<<18)+(unsigned(c.face)<<27);
}
SG PhotonCell* findCell(unsigned key,bool write) {
    if(!key) return nullptr;
    unsigned ix=hash32(key)&params.photonMask;
    for(int probe=0;probe<8;++probe) {
        PhotonCell* cell=params.photons+ix;
        unsigned stored=write?atomicCAS(&cell->key,0u,key):cell->key;
        if(stored==key || (!stored && write)) return cell;
        if(!stored) return nullptr;
        ix=(ix+1u)&params.photonMask;
    }
    return nullptr;
}
SG V photonFilter(V p,V n,V flux,bool deposit) {
    Chart c=chart(p,n);
    V total=gray(0.f);
    for(int y=0;y<2;++y) for(int x=0;x<2;++x) {
        PhotonCell* cell=findCell(cellKey(c,c.u+x,c.v+y),deposit);
        if(!cell) continue;
        float w=(x?c.fu:1.f-c.fu)*(y?c.fv:1.f-c.fv);
        if(deposit) {
            V f=flux*w;
            atomicAdd(&cell->r,f.x); atomicAdd(&cell->g,f.y); atomicAdd(&cell->b,f.z);
        } else total=total+vec(cell->r,cell->g,cell->b)*w;
    }
    return total*(c.projected/(params.photonCell*params.photonCell));
}
SG Interface filmInterface(V dir,V ng) { return solveInterface(dir,dot3(dir,ng)<0.f?ng:-ng,1.f,FILM_IOR); }
SG void followPhoton(V origin,V dir,Hit hit,Media media,V flux,int band,unsigned seed) {
    for(int bounce=0;bounce<9 && hit.t>0.f;++bounce) {
        Surface s=unpack(hit,origin,dir);
        flux=flux*beer(media.current,hit.t);
        if(!transmissive(s.material) || (s.coverage>0.f && random01(seed)<s.coverage)) {
            if(bounce>0) photonFilter(s.point,dot3(dir,s.ng)<0.f?s.ng:-s.ng,flux,true);
            return;
        }
        if(thinFilm(s.material)) {
            if(random01(seed)<filmInterface(dir,s.ng).fresnel) dir=dir-s.ng*(2.f*dot3(dir,s.ng));
            else flux=flux*s.albedo;
        } else {
            Boundary b=boundary(media,s.material,dot3(dir,s.ng)<0.f);
            Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,band,params.camera[C_TIME]);
            // Photon transport carries flux. Fresnel Russian roulette already weights
            // the branches; an eta-squared factor here would overlight a flat pool.
            if(random01(seed)<f.fresnel) dir=f.reflected;
            else { dir=f.refracted; media=b.next; }
        }
        origin=offsetPoint(s.point,s.ng,dir);
        hit=trace(origin,dir);
    }
}
extern "C" __global__ void __raygen__photons() {
    uint3 id=optixGetLaunchIndex();
    if(!params.scene || params.photonGrid<=0 || !(params.flags&CAUSTICS) || sun().y<=.025f ||
       params.camera[C_DAYLIGHT]<=.001f) return;
    int g=params.photonGrid;
    unsigned seed=hash32(id.x+g*id.y+0x9e3779b9u*(1u+unsigned(params.frame)&63u));
    if(params.flags&REFERENCE) seed=hash32(seed^unsigned(params.staticFrames)*0x2545f491u);
    V s=sun(),c=footprintCenter();
    V origin=c+vec(((id.x+random01(seed))/g-.5f)*PHOTON_SPAN,0,
                   ((id.y+random01(seed))/g-.5f)*PHOTON_SPAN)+s*122.f;
    V dir=-s;
    Hit h=trace(origin,dir,260.f);
    if(h.t<0.f || !transmissive(materialOf(h))) return;  // exclude unscattered sunlight
    V flux=sunIrradiance()*(s.y*(PHOTON_SPAN/g)*(PHOTON_SPAN/g));
    if(!(params.flags&DISPERSION)) { followPhoton(origin,dir,h,{0,0},flux,1,seed); return; }
    // Common random numbers and matched positions keep planar caustics neutral.
    followPhoton(origin,dir,h,{0,0},vec(flux.x,0,0),0,seed);
    followPhoton(origin,dir,h,{0,0},vec(0,flux.y,0),1,seed);
    followPhoton(origin,dir,h,{0,0},vec(0,0,flux.z),2,seed);
}

// ------------------------------------------------------------------ Shadow rays
// Straight shadow segment through glass, water, ice and thin films: Fresnel at each
// interface, Beer-Lambert inside, coverage of opaque frame texels. Any opaque surface
// blocks. `glass` scales the result once the ray meets a transmissive surface (the
// photon map owns that light inside its footprint); `crossed` reports such a crossing.
// `bend` redirects the ray once it leaves water (refracted key light, Fresnel already in E).
SG V shadowRay(V o,V dir,float limit,Media medium,float glass,V bend,bool& crossed) {
    crossed=false;
    if(!medium.current) {
        Hit probe=trace(o,dir,limit,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT);
        if(probe.t<0.f) return gray(1.f);
        if(glass<=1e-4f || !transmissive(materialOf(probe))) return gray(0.f);
    }
    V transmission=gray(1.f);
    for(int i=0;i<10;++i) {
        Hit h=trace(o,dir,limit);
        if(h.t<0.f) return transmission*beer(medium.current,limit<FAR_RAY?limit:(medium.current?16.f:0.f));
        Surface s=unpack(h,o,dir);
        if(!transmissive(s.material)) return gray(0.f);
        if(!crossed) transmission=gray(glass);
        crossed=true;
        transmission=transmission*(1.f-s.coverage)*beer(medium.current,h.t);
        if(thinFilm(s.material)) transmission=transmission*s.albedo*(1.f-filmInterface(dir,s.ng).fresnel);
        else {
            Boundary b=boundary(medium,s.material,dot3(dir,s.ng)<0.f);
            if(maximum(bend)>0.f && kind(b.from)==3 && !b.next.current) { dir=bend; bend=gray(0.f); limit=FAR_RAY; }
            else transmission=transmission*(1.f-interfaceAt(dir,s.ng,s.point,s.material,b,1,params.camera[C_TIME]).fresnel);
            medium=b.next;
        }
        if(maximum(transmission)<1e-4f) return gray(0.f);
        o=offsetPoint(s.point,s.ng,dir);
        limit-=h.t;
        if(limit<=0.f) return transmission;
    }
    return gray(0.f);
}
// Deferred light estimate: contribution = (crossed ? glassy : clear) * visibility.
// Every estimate at a vertex is queued and resolved by ONE shadowRay call site.
struct Shadow { V origin,dir,clear,glassy,bend; float limit,glass; };
SG float powerHeuristic(float a,float b) { a*=a; b*=b; return a/fmaxf(a+b,1e-30f); }

// --------------------------------------------------------- Participating media
// Homogeneous media with scattering: water (biome-tinted absorption) and optional air haze.
SG bool scatteringMedium(unsigned m,V& sigmaS,V& sigmaT,float& g) {
    if(params.flags&SUN_ONLY) return false;
    if(kind(m)==3) { sigmaS=waterScattering(); sigmaT=extinction(m); g=.6f; return true; }
    float haze=params.camera[C_HAZE];
    if(!m && haze>0.f) { sigmaS=vec(.60f,.80f,1.f)*haze; sigmaT=sigmaS; g=.7f; return true; }
    return false;
}
SG float henyeyGreenstein(float mu,float g) {
    float d=fmaxf(1.f+g*g-2.f*g*mu,1e-6f);
    return (1.f-g*g)/(4.f*PI*d*sqrtf(d));
}
SG V sampleHenyeyGreenstein(V dir,float g,unsigned& seed) {
    float s=2.f*random01(seed)-1.f, t=(1.f-g*g)/(1.f+g*s);
    float c=clampf((1.f+g*g-t*t)/(2.f*g),-1.f,1.f), r=sqrtf(fmaxf(0.f,1.f-c*c));
    float phi=2.f*PI*random01(seed),sp,cp;
    sincosf(phi,&sp,&cp);
    Frame f=frameOf(dir);
    return toWorld(f,vec(r*cp,r*sp,c));
}

// A scattering vertex: surface BSDF or medium phase function.
struct Scatter { Bsdf bsdf; V wo; float g; bool medium; };
SG BsdfEval evalScatter(const Scatter& v,V wi) {
    if(v.medium) { float p=henyeyGreenstein(-dot3(v.wo,wi),v.g); return {gray(p),p,gray(0.f)}; }
    return evalBsdf(v.bsdf,v.wo,wi);
}
SG Bsdf makeBsdf(const Surface& s,V wo) {
    Bsdf m;
    float side=dot3(wo,s.ng)>=0.f?1.f:-1.f;
    m.ng=s.ng*side; m.ns=s.ns*side;
    // A shading normal facing away from the viewer would leak light: fall back to ng.
    if(dot3(m.ns,wo)<=1e-4f) m.ns=m.ng;
    m.diffuse=s.albedo; m.f0=s.f0; m.alpha=s.alpha; m.translucency=s.translucency;
    m.pSpec=specularProbability(m.diffuse,m.f0,dot3(m.ns,wo));
    return m;
}

// Iterative camera path. The only recursive transport is represented explicitly
// in this loop, keeping OptiX trace depth equal to one for every path length.
SG V walk(V o,V dir,Hit h,Media media,int band,unsigned seed,int steps,V* guideAlbedo,bool skyNee) {
    V radiance=gray(0.f),throughput=gray(1.f);
    int scatterCount=0;
    float prevPdf=0.f;
    V prevPos=o;
    int prevCell=-1;
    bool envSampled=false, keyVisible=true;
    for(int i=0;i<steps;++i) {
        Surface s;
        bool hit=h.t>=0.f, front=true;
        unsigned incident=media.current;
        if(hit) {
            s=unpack(h,o,dir);
            front=dot3(dir,s.ng)<0.f;
            if(dielectric(s.material) && kind(s.material)!=3 && !front && !incident) incident=s.material;
        }
        // Free flight. Distance sampling picks one colour channel; the pdf is the
        // average over channels (spectral one-sample MIS), so chromatic media stay unbiased.
        V sigmaS,sigmaT; float g;
        Scatter vertex;
        bool inMedium=false;
        V p;
        if(scatteringMedium(incident,sigmaS,sigmaT,g) && (hit || kind(incident)==3)) {
            float tmax=hit?h.t:FAR_RAY;
            int c=min(2,int(random01(seed)*3.f));
            float tau=-logf(1.f-random01(seed))/fmaxf(component(sigmaT,c),1e-7f);
            if(tau<tmax) {
                V T=vec(expf(-sigmaT.x*tau),expf(-sigmaT.y*tau),expf(-sigmaT.z*tau));
                throughput=throughput*sigmaS*T*(3.f/fmaxf(dot3(sigmaT,T),1e-30f));
                p=o+dir*tau;
                vertex.medium=true; vertex.g=g; vertex.wo=-dir;
                inMedium=true;
            } else {
                V T=vec(expf(-sigmaT.x*tmax),expf(-sigmaT.y*tmax),expf(-sigmaT.z*tmax));
                throughput=throughput*T*(3.f/fmaxf(T.x+T.y+T.z,1e-30f));
            }
        } else if(hit) throughput=throughput*beer(incident,h.t);
        if(!inMedium) {
            if(!hit) {
                V L;
                if(!scatterCount) L=skyRadiance(dir)+keyRadiance(keyLight(),dir);
                else {
                    L=envRadiance(dir);
                    if(envSampled) L=L*powerHeuristic(prevPdf,envPdf(dir));
                    KeyLight k=keyLight();
                    if(keyVisible && !media.current)
                        L=L+keyRadiance(k,dir)*powerHeuristic(prevPdf,1.f/k.solid);
                }
                radiance=radiance+throughput*L*beer(media.current,media.current?16.f:0.f);
                break;
            }
            bool opaque=!transmissive(s.material) || (s.coverage>0.f && random01(seed)<s.coverage);
            if(!opaque) {
                if(thinFilm(s.material)) {
                    if(random01(seed)<filmInterface(dir,s.ng).fresnel) dir=dir-s.ng*(2.f*dot3(dir,s.ng));
                    else throughput=throughput*s.albedo;
                } else {
                    Boundary b=boundary(media,s.material,front);
                    Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,band,params.camera[C_TIME]);
                    if(random01(seed)<f.fresnel) dir=f.reflected;
                    else {
                        dir=f.refracted; media=b.next;
                        throughput=throughput*(f.eta*f.eta);  // camera paths transport radiance
                    }
                }
                // Light seen through a dielectric after a scattering vertex belongs to the
                // photon map / transmissive shadow rays, never to the sun cone.
                if(scatterCount) keyVisible=false;
                o=offsetPoint(s.point,s.ng,dir);
                h=trace(o,dir);
                continue;
            }
            if(kind(s.material)==5 && front) {
                float w=scatterCount?powerHeuristic(prevPdf,emitterPdf(prevCell,prevPos,s,dir)):1.f;
                radiance=radiance+throughput*s.emission*w;
            }
            p=s.point;
            vertex.medium=false;
            vertex.wo=-dir;
            vertex.bsdf=makeBsdf(s,vertex.wo);
            if(guideAlbedo && !scatterCount) *guideAlbedo=vec(sat(s.albedo.x+s.f0.x),sat(s.albedo.y+s.f0.y),sat(s.albedo.z+s.f0.z));
        }
        // ---- next-event estimation at the scattering vertex
        Shadow jobs[3];
        int count=0;
        V ng=inMedium?gray(0.f):vertex.bsdf.ng;
        V origin=p;
        float mapped=0.f;
        KeyLight k=keyLightIn(media);
        if(!inMedium) {
            const Bsdf& m=vertex.bsdf;
            V diffuseOverPi=m.diffuse*(gray(1.f)-schlick(m.f0,dot3(m.ns,vertex.wo)))*((1.f-m.translucency)/PI);
            mapped=k.sun?photonCoverage(p):0.f;
            if(mapped>0.f) radiance=radiance+throughput*diffuseOverPi*photonFilter(p,m.ng,gray(0.f),false)*mapped;
            // Optional artistic floor (0 in reference mode) so sealed caves are not pure black.
            if(!scatterCount && !(params.flags&REFERENCE))
                radiance=radiance+throughput*diffuseOverPi*(PI*params.camera[C_AMBIENT])*vec(.80f,.90f,1.10f);
        }
        if(maximum(k.E)>1e-7f && !((params.flags&SUN_ONLY) && !k.sun)) {
            V wi=sampleCone(k.dir,k.cosMax,seed);
            BsdfEval e=evalScatter(vertex,wi);
            if(maximum(e.value)>0.f) {
                // L/pdf = (E/solid)/(1/solid). Through a dielectric inside the photon footprint
                // the photon map owns the diffuse lobe; the glossy lobe keeps this ray.
                V full=throughput*e.value*k.E, glassy=throughput*(e.value-e.diffuse*mapped)*k.E;
                jobs[count++]={inMedium?origin:offsetPoint(origin,ng,wi),wi,full*powerHeuristic(1.f/k.solid,e.pdf),glassy,
                               k.bend,FAR_RAY,1.f};
            }
        }
        {
            V wi,L; float distance,pdf;
            if(!(params.flags&(SUN_ONLY|NO_NEE)) && sampleEmitter(p,seed,wi,distance,L,pdf)) {
                BsdfEval e=evalScatter(vertex,wi);
                if(maximum(e.value)>0.f) {
                    V w=throughput*e.value*L*(powerHeuristic(pdf,e.pdf)/pdf);
                    V start=inMedium?origin:offsetPoint(origin,ng,wi);
                    jobs[count++]={start,wi,w,w,gray(0.f),distance-SHADOW_GAP,1.f};
                }
            }
        }
        bool nee=skyNee && !scatterCount && !(params.flags&(SUN_ONLY|NO_NEE));
        if(nee) {
            V wi,L; float pdf;
            if(sampleEnv(seed,wi,L,pdf)) {
                BsdfEval e=evalScatter(vertex,wi);
                if(maximum(e.value)>0.f) {
                    V w=throughput*e.value*L*(powerHeuristic(pdf,e.pdf)/pdf);
                    jobs[count++]={inMedium?origin:offsetPoint(origin,ng,wi),wi,w,w,gray(0.f),FAR_RAY,1.f};
                }
            }
        }
        #pragma unroll 1
        for(int j=0;j<count;++j) {
            bool crossed;
            V T=shadowRay(jobs[j].origin,jobs[j].dir,jobs[j].limit,media,jobs[j].glass,jobs[j].bend,crossed);
            radiance=radiance+(crossed?jobs[j].glassy:jobs[j].clear)*T;
        }
        // ---- continue the path
        ++scatterCount;
        if(!(params.flags&GI) || i+1>=steps) break;
        V wi;
        if(inMedium) {
            wi=sampleHenyeyGreenstein(dir,vertex.g,seed);
            prevPdf=henyeyGreenstein(dot3(dir,wi),vertex.g);
        } else {
            if(!sampleBsdf(vertex.bsdf,vertex.wo,seed,wi)) break;
            BsdfEval e=evalBsdf(vertex.bsdf,vertex.wo,wi);
            if(!(e.pdf>0.f) || maximum(e.value)<=0.f) break;
            throughput=throughput*e.value*(1.f/e.pdf);
            prevPdf=e.pdf;
        }
        if(scatterCount>=2) {
            float survive=clampf(maximum(throughput),.20f,.86f);
            if(random01(seed)>survive) break;
            throughput=throughput/survive;
        }
        prevPos=p; prevCell=params.flags&NO_NEE?-1:lightCellOf(p);
        envSampled=nee; keyVisible=true;
        dir=wi;
        o=inMedium?p:offsetPoint(p,ng,dir);
        h=trace(o,dir);
    }
    return radiance;
}
// Where a world point (or a direction, for the sky) was in the previous frame, in
// continuous pixel coordinates of the previous image.
SG bool previousPixel(V world,bool direction,float& px,float& py) {
    const float* c=params.previous;
    V rel=direction?world:world-read3(c);
    float z=dot3(rel,read3(c+3));
    if(!params.historyValid || z<=1e-4f) return false;
    px=(.5f+.5f*dot3(rel,read3(c+6))/(z*c[12]*c[13]))*params.prevWidth;
    py=(.5f+.5f*dot3(rel,read3(c+9))/(z*c[12]))*params.prevHeight;
    return true;
}
SG void writeMotion(uint3 id,int at,V world,bool direction,float gloss,V normal) {
    float px=0.f,py=0.f;
    bool ok=previousPixel(world,direction,px,py);
    if(params.motion) params.motion[at]=four(vec(px,py,gloss),ok?1.f:0.f);
    if(params.flow) {
        params.flow[2*at]=ok?id.x+.5f-px:0.f;
        params.flow[2*at+1]=ok?id.y+.5f-py:0.f;
    }
    if(params.normalGuide) params.normalGuide[at]=four(normal,0.f);
}
// Camera path starts after the primary hit. All of them run through one walk() site.
struct Start { V origin,dir,weight; Media media; int band,steps; bool guide,skyNee,traced; };
extern "C" __global__ void __raygen__camera() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    unsigned seed=hash32(at^hash32(unsigned(params.frame)+0x548de12u));
    bool reference=params.flags&REFERENCE;
    float jx=reference?random01(seed):.5f, jy=reference?random01(seed):.5f;
    V eye=cameraOrigin(),dir=rayDirection(params.camera,id.x+jx,id.y+jy);
    float radius=params.camera[C_RADIUS]>0.f?params.camera[C_RADIUS]:FAR_RAY;
    float farClip=radius*1.75f;
    Hit h=trace(eye,dir,farClip);
    if(h.t<0.f) {
        // Vanilla keeps drawing its own sky (clouds, celestial sprites) unless an HDRI replaces it.
        params.sample[at]=four(skyRadiance(dir)+keyRadiance(keyLight(),dir),params.hdri?1.f:0.f);
        params.guide[at]={0,0,0,0};
        writeMotion(id,at,dir,true,0.f,-dir);
        if(params.albedo) params.albedo[at]=four(gray(1.f),params.hdri?1.f:0.f);
        return;
    }
    Surface first=unpack(h,eye,dir);
    Media medium={params.camera[C_UNDERWATER]>.5f?3u:0u,0u};
    V result=gray(0.f);
    V guideAlbedo=first.albedo;
    int steps=max(2,min(12,params.bounces));
    Start starts[4];
    int count=0;
    V sigmaS,sigmaT; float g;
    // The deterministic interface split needs a clear first segment and a pure dielectric
    // hit; scattering camera media and glass frame texels take the stochastic path.
    bool glassy=dielectric(first.material) && first.coverage<=0.f && !scatteringMedium(medium.current,sigmaS,sigmaT,g);
    Boundary b{};
    if(!glassy) starts[count++]={eye,dir,gray(1.f),medium,1,steps,false,true,true};
    else {
        bool front=dot3(dir,first.ng)<0.f;
        b=boundary(medium,first.material,front);
        Interface green=interfaceAt(dir,first.ng,first.point,first.material,b,1,params.camera[C_TIME]);
        // Split bands only where glass acts as a prism. A parallel slab (panes, walls of
        // glass blocks) re-collimates every band, and water's dn ~ .006 is invisible.
        bool split=(params.flags&DISPERSION) && kind(first.material)!=3 && green.fresnel<1.f;
        if(split) {
            V inside=offsetPoint(first.point,first.ng,green.refracted);
            Hit exit=trace(inside,green.refracted,8.f);
            if(exit.t>0.f && fabsf(dot3(unpack(exit,inside,green.refracted).ng,first.ng))>.9999f) split=false;
        }
        // Deterministically split this first interface. Tiny Fresnel probabilities
        // no longer produce rare, very bright reflections while the camera moves.
        V fresnel=gray(green.fresnel);
        if(split) {
            for(int k=0;k<3;k+=2) {
                Interface f=interfaceAt(dir,first.ng,first.point,first.material,b,k,params.camera[C_TIME]);
                if(k==0) fresnel.x=f.fresnel; else fresnel.z=f.fresnel;
                if(f.fresnel<1.f)
                    starts[count++]={offsetPoint(first.point,first.ng,f.refracted),f.refracted,
                                     vec(k==0,0,k==2)*((1.f-f.fresnel)*f.eta*f.eta),b.next,k,steps-1,false,false,false};
            }
        }
        starts[count++]={offsetPoint(first.point,first.ng,green.reflected),green.reflected,fresnel,
                         {b.from,medium.outer},1,steps-1,green.fresnel>.999f,true,false};
        if(green.fresnel<1.f)
            starts[count++]={offsetPoint(first.point,first.ng,green.refracted),green.refracted,
                             (split?vec(0,1,0):gray(1.f))*((1.f-green.fresnel)*green.eta*green.eta),
                             b.next,1,steps-1,true,true,false};
    }
    #pragma unroll 1
    for(int j=0;j<count;++j) {
        const Start& s=starts[j];
        Hit start=s.traced?h:trace(s.origin,s.dir);
        result=result+s.weight*walk(s.origin,s.dir,start,s.media,s.band,seed,s.steps,
                                    s.guide && params.albedo?&guideAlbedo:nullptr,s.skyNee);
    }
    if(glassy) result=result*beer(b.from,h.t);
    V travel=dir*h.t;
    float edge=fmaxf(fabsf(travel.x),fmaxf(fabsf(travel.z),fabsf(travel.y)));
    float fade=sat((radius-edge)/fmaxf(4.f,radius*.42f));
    float coverage=fade*fade*(3.f-2.f*fade);
    if(params.albedo) params.albedo[at]=four(guideAlbedo,coverage);
    V normal=dot3(dir,first.ng)<0.f?first.ng:-first.ng;
    float guideClass=kind(first.material)==3?2.f:dielectric(first.material)?1.5f:1.f;
    params.sample[at]=four(result,coverage);
    params.guide[at]=four(normal*guideClass,h.t);
    writeMotion(id,at,first.point,false,dielectric(first.material)?1.f:1.f-sqrtf(first.alpha),normal);
}

// ------------------------------------------------------------- Exposure and output
SG float exposureValue() {
    if(params.camera[C_MANUAL]>0.f) return params.camera[C_MANUAL];
    float e=params.exposure?params.exposure[0]:0.f;
    return e>0.f?e:.83f;
}
SG unsigned displayColor(V c,float alpha) {
    // Continuous filmic shoulder with a neutral white point followed by sRGB.
    float a[3]={c.x,c.y,c.z}, exposure=exposureValue();
    unsigned out=__float2uint_rn(sat(alpha)*255.f)<<24;
    for(int i=0;i<3;++i) {
        float x=fmaxf(0.f,a[i])*exposure;
        float film=sat((x*(2.51f*x+.03f))/(x*(2.43f*x+.59f)+.14f));
        float gamma=film<=.0031308f?12.92f*film:1.055f*powf(film,1.f/2.4f)-.055f;
        out|=(__float2uint_rn(sat(gamma)*255.f)<<(8*i));
    }
    return out;
}
// Center-weighted log-luminance histogram over a sparse 1/16 pixel subset.
SG void meter(uint3 id,V c) {
    if(!params.histogram || (id.x&3u) || (id.y&3u)) return;
    float ev=log2f(fmaxf(luminance(c),1e-7f));
    int bin=min(EXPOSURE_BINS-1,max(0,int((ev+16.f)*(EXPOSURE_BINS/20.f))));
    float cx=(id.x+.5f)/params.width-.5f, cy=(id.y+.5f)/params.height-.5f;
    atomicAdd(params.histogram+bin,cx*cx+cy*cy<.09f?3u:1u);
}
extern "C" __global__ void __raygen__resolve() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    F4 current=params.sample[at], guide=params.guide[at];
    V c=color3(current);
    if(params.flags&REFERENCE) {
        // Progressive reference: plain running mean of independent jittered frames while
        // the camera is static. No spatial filter, no cap, no denoiser: unbiased pixels.
        F4 hist=params.prevHistory[at];
        float count=params.staticFrames>0 && params.historyValid && hist.w>0.f?hist.w+1.f:1.f;
        V mean=count>1.f?mix3(color3(hist),c,1.f/count):c;
        meter(id,mean);
        params.history[at]=four(mean,count);
        params.output[at]=displayColor(mean,current.w);
        return;
    }
    // Temporal accumulation along motion vectors: bilinear history fetch where every
    // tap is checked against the previous depth/normal guide (no spatial pre-filter;
    // the temporal denoiser does spatial work with flow, albedo and normal guides).
    V filtered=c;
    float count=1.f;
    F4 mv=params.motion[at];
    if(params.historyValid && mv.w>0.f) {
        bool sky=guide.w<=0.f;
        V n=color3(guide);
        float n2=dot3(n,n);
        V world=cameraOrigin()+rayDirection(params.camera,id.x+.5f,id.y+.5f)*guide.w;
        V rel=world-read3(params.previous);
        float predicted=sqrtf(dot3(rel,rel)), tolerance=.04f+.012f*predicted;
        float fx=mv.x-.5f, fy=mv.y-.5f;
        int x0=__float2int_rd(fx), y0=__float2int_rd(fy);
        float ax=fx-x0, ay=fy-y0, wsum=0.f, nsum=0.f;
        V sum=gray(0.f);
        for(int k=0;k<4;++k) {
            int x=x0+(k&1), y=y0+(k>>1);
            float w=((k&1)?ax:1.f-ax)*((k>>1)?ay:1.f-ay);
            if(w<=1e-4f || unsigned(x)>=unsigned(params.prevWidth) || unsigned(y)>=unsigned(params.prevHeight)) continue;
            int prev=y*params.prevWidth+x;
            F4 g=params.prevGuide[prev], hist=params.prevHistory[prev];
            bool ok=sky?g.w<=0.f:(g.w>0.f && fabsf(g.w-predicted)<tolerance && fabsf(dot3(n,color3(g))-n2)<.07f);
            if(!ok || !(hist.w>0.f)) continue;
            sum=sum+color3(hist)*w; wsum+=w; nsum+=hist.w*w;
        }
        if(wsum>.05f) {
            // Long history while still; glossy and refractive surfaces change with the
            // view, and animated water with time, so they keep a short history.
            bool still=params.staticFrames>0;
            bool movingWater=params.camera[C_TIME]!=params.previous[C_TIME] && n2>3.f;
            float gloss=mv.z, cap=movingWater?5.f:still?64.f:24.f+(6.f-24.f)*gloss*gloss;
            count=fminf(nsum/wsum+1.f,cap);
            filtered=mix3(sum*(1.f/wsum),c,1.f/count);
        }
    }
    meter(id,filtered);
    // Diagnostics: mean temporal history length over the metered pixels.
    if(params.histogram && !(id.x&3u) && !(id.y&3u)) {
        atomicAdd(params.histogram+EXPOSURE_BINS,unsigned(count));
        atomicAdd(params.histogram+EXPOSURE_BINS+1,1u);
    }
    params.history[at]=four(filtered,count);
    if(!(params.flags&DENOISE)) params.output[at]=displayColor(filtered,current.w);
}
// Runs once after the frame: robust mean of the 45..97th percentile in log2 space,
// partial adaptation (dark scenes end ~1 stop darker than daylight), asymmetric speed.
extern "C" __global__ void __raygen__exposure() {
    unsigned* bins=params.histogram;
    float* state=params.exposure;
    if(!bins || !state) return;
    float total=0.f;
    for(int i=0;i<EXPOSURE_BINS;++i) total+=float(bins[i]);
    if(total<1.f) return;
    float lo=.45f*total,hi=.97f*total,acc=0.f,sum=0.f,weight=0.f;
    for(int i=0;i<EXPOSURE_BINS;++i) {
        float c=float(bins[i]), a=fmaxf(acc,lo), b=fminf(acc+c,hi);
        if(b>a) { sum+=((i+.5f)*(20.f/EXPOSURE_BINS)-16.f)*(b-a); weight+=b-a; }
        acc+=c;
        bins[i]=0u;
    }
    if(bins[EXPOSURE_BINS+1]) state[2]=float(bins[EXPOSURE_BINS])/float(bins[EXPOSURE_BINS+1]);
    bins[EXPOSURE_BINS]=bins[EXPOSURE_BINS+1]=0u;
    if(weight<=0.f) return;
    float average=sum/weight;
    float target=clampf(log2f(.30f)-.80f*average+params.camera[C_EV],-4.f,7.f);
    float now=state[0]>0.f?log2f(state[0]):target;
    if(!(now==now)) now=target;
    now+=(target-now)*(target>now?.035f:.07f);
    state[0]=exp2f(now);
    state[1]=exp2f(average);
}

extern "C" __global__ void __raygen__display() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    params.output[at]=displayColor(color3(params.denoised[at]),params.albedo[at].w);
}
