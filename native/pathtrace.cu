#include <optix.h>
#include <optix_device.h>
#include "bsdf.cuh"
#include "nrc.cuh"

extern "C" { __constant__ Params params; }
// SUN_ONLY: analytic optics tests. REFERENCE: progressive unbiased accumulation.
// NO_NEE: emitters and sky reached by BSDF sampling only (MIS consistency test).
constexpr int GI=1, CAUSTICS=2, DISPERSION=4, DENOISE=8, SUN_ONLY=16, REFERENCE=32, NO_NEE=64, NRC=128;
constexpr float FAR_RAY=320.f;
constexpr float PHOTON_SPAN=36.f;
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
    V point,ng,ns,albedo,f0,emission;
    float alpha,translucency,coverage,area;
    unsigned material,instance,quad;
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
    s.point=origin+dir*h.t; s.ng=n; s.ns=n; s.material=m; s.instance=h.instance; s.quad=h.primitive>>1;
    s.albedo=gray(1.f); s.f0=gray(.04f); s.alpha=.25f;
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
// The baked table only decides where to sample (and its pdf); the light that arrives is always
// the actual sky in that direction, so features smaller than a table cell keep their energy.
SG V envRadiance(V d) { return skyRadiance(d); }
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
    radiance=skyRadiance(dir);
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
SG V emitterCenter(const Emitter& e) { return color3(e.corner)+(color3(e.edgeU)+color3(e.diag)+color3(e.edgeV))*.25f; }
// Uniform point on the face's two triangles (r0 picks the triangle by area), with its atlas
// coordinates and the triangle's unit normal: the same geometry the BVH traces.
SG void emitterPoint(const Emitter& e,float r0,float r1,float r2,V& point,float& u,float& v,V& normal) {
    const bool first=r0<e.diag.w;
    const V ea=first?color3(e.edgeU):color3(e.diag), eb=first?color3(e.diag):color3(e.edgeV);
    const float s=sqrtf(r1), a=s*(1.f-r2), b=s*r2;
    point=color3(e.corner)+ea*a+eb*b;
    u=e.edgeU.w+(first?e.uv.x:e.uv2.x)*a+(first?e.uv2.x:e.uv.z)*b;
    v=e.edgeV.w+(first?e.uv.y:e.uv2.y)*a+(first?e.uv2.y:e.uv.w)*b;
    normal=unit(cross3(ea,eb));
}
// Emitted radiance at atlas coordinates (u,v) on the face, identical to what a camera hit sees.
SG V emitterRadiance(const Emitter& e,float u,float v) {
    unsigned t=texel(u,v);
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
// Light-sampling pdf (solid angle at p) of direction w for the emitter face that a BSDF
// path hit, 0 if the light-grid cell around p cannot select that face. Faces are matched
// by integer (instance, quad) identity, exact at any world coordinate. Light sampling
// connects p to the face along a straight line, so the density is evaluated where the
// straight extension of w meets the face: a path shifted sideways by a glass slab keeps
// MIS weights that sum to one.
SG float emitterPdf(int cell,V p,V w,const Surface& hit) {
    if(cell<0) return 0.f;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k) {
        const Emitter& e=params.emitters[slots[k].index];
        if(__float_as_uint(e.ident.x)!=hit.instance || __float_as_uint(e.ident.y)!=hit.quad) continue;
        for(int tri=0;tri<2;++tri) {
            const V ea=tri?color3(e.diag):color3(e.edgeU), eb=tri?color3(e.edgeV):color3(e.diag), n=cross3(ea,eb);
            const float n2=dot3(n,n), facing=dot3(n,w);
            if(facing>=0.f || n2<=0.f) continue;
            const float t=dot3(n,color3(e.corner)-p)/facing;
            if(t<=0.f) continue;
            const V q=p+w*t-color3(e.corner);
            const float a=dot3(cross3(q,eb),n)/n2, b=dot3(cross3(ea,q),n)/n2;
            if(a<0.f || b<0.f || a+b>1.f) continue;
            // Uniform area sampling over both triangles: p = p_sel t^2 / (A cos), cos = -n.w/|n|.
            return slotProbability(slots,k)*t*t*sqrtf(n2)/(-facing*e.corner.w);
        }
        return 0.f;
    }
    return 0.f;
}
// target/targetNg: the sampled point on the emitter and its unit normal (for the shadow-ray endpoint).
SG bool sampleEmitter(V p,unsigned& seed,V& dir,float& distance,V& radiance,float& pdf,V& target,V& targetNg) {
    int cell=lightCellOf(p);
    if(cell<0) return false;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    float u=random01(seed);
    int k=0;
    while(k<LIGHT_SLOTS-1 && slots[k].cdf<=u) ++k;
    if(slots[k].index==0xffffffffu) return false;
    const Emitter& e=params.emitters[slots[k].index];
    const float r0=random01(seed),r1=random01(seed),r2=random01(seed), area=e.corner.w;
    float tu,tv;
    emitterPoint(e,r0,r1,r2,target,tu,tv,targetNg);
    V delta=target-p;
    float d2=dot3(delta,delta);
    if(d2<1e-6f || area<=0.f) return false;
    distance=sqrtf(d2);
    dir=delta*(1.f/distance);
    float cosB=-dot3(targetNg,dir);
    if(cosB<=0.f) return false;
    radiance=emitterRadiance(e,tu,tv);
    if(maximum(radiance)<=0.f) return false;
    pdf=slotProbability(slots,k)*d2/(area*cosB);
    return true;
}

SG V rayDirectionSized(const float* cam,float px,float py,int width,int height) {
    float x=(2.f*px/width-1.f)*cam[12]*cam[13],y=(2.f*py/height-1.f)*cam[12];
    return unit(read3(cam+3)+read3(cam+6)*x+read3(cam+9)*y);
}
SG V rayDirection(const float* cam,float px,float py) { return rayDirectionSized(cam,px,py,params.width,params.height); }

// ---------------------------------------------------------------- Photon caustics
// Photons are sampled uniformly across a HORIZONTAL square. Each one carries
// E_perpendicular * abs(sun.y) * squareArea / photonCount units of flux.
SG V footprintCenter() {
    V eye=cameraOrigin(), f=read3(params.camera+3);
    return vec(floorf(eye.x+f.x*9.f),eye.y,floorf(eye.z+f.z*9.f));
}
SG float photonCoverage(V p) {
    // The photon map is a consistent (biased) estimator: never used in reference mode.
    if(!(params.flags&CAUSTICS) || (params.flags&REFERENCE) || params.photonGrid<=0 || sun().y<=.025f) return 0.f;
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
SG V hazeSigma() { return vec(.60f,.80f,1.f)*params.camera[C_HAZE]; }
// Extinction along a segment of the medium it travels in, including optional air haze.
SG V mediumTransmittance(unsigned m,float d) {
    V a=m?extinction(m):(params.flags&SUN_ONLY)?gray(0.f):hazeSigma();
    return vec(expf(-a.x*d),expf(-a.y*d),expf(-a.z*d));
}
// Rays that leave the traced geometry inside a medium: water and glass continue for 16
// blocks, the air haze layer for 96. Camera paths and shadow rays use the same depth.
SG float openDepth(unsigned m) { return m?16.f:96.f; }
SG float currentExposure() {
    if(params.camera[C_MANUAL]>0.f) return params.camera[C_MANUAL];
    float e=params.exposure?params.exposure[0]:0.f;
    return e>0.f?e:.83f;
}
// Straight shadow segment through glass, ice, water and thin films. Fresnel is evaluated
// with the refracted direction carried along the (straight) segment, so a parallel slab
// transmits (1-R1)(1-R2) instead of hitting false total internal reflection; Beer-Lambert
// uses the refracted path length; opaque frame texels count by coverage. A straight line
// is a valid light path only if every volume it enters is left through a parallel face.
// Other crossings (into or out of water, non-parallel glass) are occluded, and the BSDF
// strategy owns that light with MIS weight 1. Reference mode occludes every dielectric.
// `bend` is the flat-water key light: where the ray leaves water it continues along the
// air-side direction (Fresnel is already in E). `extra` is the contact gap cut off finite
// light connections; it still counts as optical path length.
SG V shadowRay(V o,V dir,float limit,float extra,Media medium,V bend,bool& crossed,unsigned& seed) {
    crossed=false;
    // A finite connection keeps its endpoint while the origin steps past interfaces (each step
    // adds a small surface offset), so it neither overshoots onto the lamp nor stops short.
    const bool finite=limit<FAR_RAY;
    const V end=o+dir*limit;
    const bool strict=params.flags&REFERENCE;
    bool probing=!medium.current, entered=false;
    V transmission=gray(1.f), optical=dir, entry=gray(0.f);
    for(int i=probing?-1:0;i<64;++i) {
        // Probe and transmissive walk share this single optixTrace call site.
        Hit h=trace(o,dir,limit,probing?OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT:OPTIX_RAY_FLAG_NONE);
        if(probing) {
            // A miss of an unbounded ray (sun, sky) ends in the open haze layer, exactly as an escaping
            // camera/BSDF ray does; only finite connections use their remaining distance.
            if(h.t<0.f) return mediumTransmittance(0,finite?limit+extra:openDepth(0));
            unsigned m=materialOf(h);
            if(!transmissive(m) || (strict && dielectric(m))) return gray(0.f);
            probing=false;
            continue;
        }
        if(h.t<0.f) {
            if(entered) return gray(0.f);   // ends inside a volume it refracted into
            return transmission*mediumTransmittance(medium.current,finite?limit+extra:openDepth(medium.current));
        }
        Surface s=unpack(h,o,dir);
        if(!transmissive(s.material) || (strict && dielectric(s.material))) return gray(0.f);
        crossed=true;
        float path=entered?h.t*fabsf(dot3(dir,entry))/fmaxf(fabsf(dot3(optical,entry)),1e-3f):h.t;
        transmission=transmission*mediumTransmittance(medium.current,path)*(1.f-s.coverage);
        if(thinFilm(s.material)) transmission=transmission*s.albedo*(1.f-filmInterface(optical,s.ng).fresnel);
        else {
            bool front=dot3(dir,s.ng)<0.f;
            Boundary b=boundary(medium,s.material,front);
            V face=front?s.ng:-s.ng;
            bool entering=!medium.current && b.next.current, leaving=medium.current && !b.next.current;
            if(leaving && !entered && maximum(bend)>0.f && kind(b.from)==3) {
                dir=bend; optical=bend; bend=gray(0.f); limit=FAR_RAY;
            } else {
                if(entering && !entered) { entered=true; entry=face; }
                else if(leaving && entered && fabsf(dot3(face,entry))>.9999f) entered=false;
                else return gray(0.f);
                Interface f=interfaceAt(optical,s.ng,s.point,s.material,b,1,params.camera[C_TIME]);
                if(f.fresnel>=1.f) return gray(0.f);
                transmission=transmission*(1.f-f.fresnel);
                optical=f.refracted;
            }
            medium=b.next;
        }
        // Weak or long chains end by roulette with compensation, not by a hard cut-off.
        float strength=maximum(transmission);
        float survive=fminf(1.f,strength*1e3f)*(i>=12?.85f:1.f);
        if(survive<1.f) {
            if(random01(seed)>=survive) return gray(0.f);
            transmission=transmission*(1.f/survive);
        }
        o=offsetPoint(s.point,s.ng,dir);
        limit=finite?dot3(end-o,dir):limit-h.t;
        if(limit<=0.f) return entered?gray(0.f):transmission;
    }
    return gray(0.f);
}
// Deferred light estimate: contribution (crossed ? glassy : clear) * visibility, and its
// part carried by the first surface's diffuse lobe (crossed ? glassyD : clearD) * visibility.
struct Shadow { V origin,dir,clear,glassy,clearD,glassyD,bend; float limit,extra; };
SG float powerHeuristic(float a,float b) { a*=a; b*=b; return a/fmaxf(a+b,1e-30f); }
SG V ratio3(V a,V b) {
    return vec(b.x>1e-20f?sat(a.x/b.x):0.f,b.y>1e-20f?sat(a.y/b.y):0.f,b.z>1e-20f?sat(a.z/b.z):0.f);
}
SG float finite1(float x) { return (__float_as_uint(x)&0x7f800000u)!=0x7f800000u?x:0.f; }
SG V finite3(V v) { return vec(finite1(v.x),finite1(v.y),finite1(v.z)); }

// --------------------------------------------------------- Participating media
// Homogeneous media with scattering: water (biome-tinted absorption) and optional air haze.
SG bool scatteringMedium(unsigned m,V& sigmaS,V& sigmaT,float& g) {
    if(params.flags&SUN_ONLY) return false;
    if(kind(m)==3) { sigmaS=waterScattering(); sigmaT=extinction(m); g=.6f; return true; }
    if(!m && params.camera[C_HAZE]>0.f) { sigmaS=hazeSigma(); sigmaT=sigmaS; g=.7f; return true; }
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
// What the first, camera-visible surface contributes through its diffuse lobe (albedo
// still included), its albedo, and whether the photon map lit it.
struct Demod { V diffuse,albedo; bool valid,caustic; };

// Karis' analytic fit of the split-sum specular albedo (DLSS guide input, NRC factorization).
SG V specularAlbedo(V f0,float roughness,float nv) {
    float r0=1.f-roughness, r1=.0425f-.0275f*roughness, r2=1.04f-.572f*roughness, r3=.022f*roughness-.04f;
    float a004=fminf(r0*r0,exp2f(-9.28f*nv))*r0+r1;
    return f0*(r2-1.04f*a004)+gray(fmaxf(0.f,1.04f*a004+r3));
}
// First diffuse-like surface along a camera path, for denoiser guides (primary surface
// replacement: through clear glass or water the guides describe what is seen behind it).
struct GuideSurface { V point,normal,albedo,f0; float alpha,distance; bool valid; };

// Iterative camera path. The only recursive transport is represented explicitly
// in this loop, keeping OptiX trace depth equal to one for every path length.
// maxScatter counts scattering vertices only; interface events do not use up bounces.
// nrc: 0 off; 1 training path (records its first vertices); 2 end at the second vertex into the
// neural radiance cache (a query for the batched inference pass, added to `pixel` afterwards);
// 3 training path whose image contribution still ends into the cache like its neighbours (the
// full path continues only to produce training targets).
SG V walk(V o,V dir,Hit h,bool traced,Media media,int band,unsigned seed,int maxScatter,
          V* guideAlbedo,bool skyNee,Demod* demod,int nrc,GuideSurface* surface=nullptr,unsigned pixel=0,
          bool sunDisc=true,bool scatterOnly=false) {
    float travelled=0.f;
    unsigned records[4];
    int recorded=0;
    bool frozen=false;
    V imageRadiance=gray(0.f), imageDiffuse=gray(0.f);
    const bool strict=params.flags&REFERENCE;
    V radiance=gray(0.f),throughput=gray(1.f),share=gray(0.f),diffuseRadiance=gray(0.f),entry=gray(0.f);
    int scatterCount=0, chain=0;
    float prevPdf=0.f, eta2=1.f;
    V prevPos=o, prevDir=dir;
    int prevCell=-1;
    // keyVisible: in real time the sun seen through a dielectric belongs to the photon map
    // and the transmissive shadow rays. bent/entered: since the last scattering vertex the
    // path changed direction at an interface, or is inside a volume it refracted into, so
    // no light-sampling strategy can produce it and light reached now takes MIS weight 1.
    bool envSampled=false, keyVisible=true, bent=false, entered=false, direct=true, nee=false;
    // Share of a sun hit the BSDF strategy still owns after a dielectric crossing that no straight
    // shadow ray could follow: all of it, except the diffuse lobe where the photon map covers it.
    V sunShare=gray(1.f);
    // Under water, light sampling already covers the sun through the flat surface (refracted cone,
    // keyLightIn). exitOnly: the BSDF path from a water vertex has so far only left through the
    // surface (plus parallel slabs), i.e. the same light path; then the sun hit is not counted again.
    bool fromWater=false;
    int exitState=0;            // 0 nothing crossed yet, 1 left the water only, 2 anything else
    // last: the path reached its scattering cap; this segment only collects what it hits (emitters,
    // sky, sun) so every light keeps a sampling strategy at the final vertex.
    bool last=false;
    for(int events=0;events<(strict?4096:96);++events) {
        if(!traced) h=trace(o,dir);     // the walk's only closest-hit call site
        traced=false;
        if(!scatterCount && h.t>0.f) travelled+=h.t;
        Surface s;
        bool hit=h.t>=0.f, front=true;
        unsigned incident=media.current;
        if(hit) {
            s=unpack(h,o,dir);
            front=dot3(dir,s.ng)<0.f;
            if(dielectric(s.material) && kind(s.material)!=3 && !front && !incident) incident=s.material;
            // Denoiser guide: the first opaque surface along the camera path, recorded before any
            // random decision of this segment (medium scattering, coverage) so it is the same every frame.
            if(surface && !scatterCount && !surface->valid && (!transmissive(s.material) || s.coverage>=.5f)) {
                Bsdf gb=makeBsdf(s,-dir);
                *surface={s.point,gb.ns,gb.diffuse,s.f0,s.alpha,travelled,true};
            }
        }
        // Free flight. Only SCATTERING collisions are sampled (density sigmaS exp(-sigmaS t));
        // absorption is applied analytically along the segment. Sampling the full extinction
        // instead turned every absorbed photon into a "collision": through 4 blocks of water 40%
        // of the camera rays ended as dim scattered paths and the rest carried the compensation,
        // which is per-pixel noise on everything seen through water. The colour channel is picked
        // in proportion to the current throughput and the pdf is the matching mixture: unbiased.
        V sigmaS,sigmaT; float g;
        Scatter vertex;
        bool inMedium=false, scatters=scatteringMedium(incident,sigmaS,sigmaT,g);
        V p;
        if(scatters) {
            float tmax=hit?h.t:openDepth(incident);
            V pick=vec(fmaxf(throughput.x,0.f),fmaxf(throughput.y,0.f),fmaxf(throughput.z,0.f));
            float mass=pick.x+pick.y+pick.z;
            pick=mass>0.f?pick*(1.f/mass):gray(1.f/3.f);
            float u=random01(seed);
            int c=u<pick.x?0:u<pick.x+pick.y?1:2;
            float tau=-logf(1.f-random01(seed))/fmaxf(component(sigmaS,c),1e-7f);
            if(tau<tmax) {
                V T=vec(expf(-sigmaT.x*tau),expf(-sigmaT.y*tau),expf(-sigmaT.z*tau));
                V S=vec(expf(-sigmaS.x*tau),expf(-sigmaS.y*tau),expf(-sigmaS.z*tau));
                throughput=throughput*sigmaS*T*(1.f/fmaxf(dot3(pick,sigmaS*S),1e-30f));
                p=o+dir*tau;
                vertex.medium=true; vertex.g=g; vertex.wo=-dir;
                inMedium=true;
            } else {
                V T=vec(expf(-sigmaT.x*tmax),expf(-sigmaT.y*tmax),expf(-sigmaT.z*tmax));
                V S=vec(expf(-sigmaS.x*tmax),expf(-sigmaS.y*tmax),expf(-sigmaS.z*tmax));
                throughput=throughput*T*(1.f/fmaxf(dot3(pick,S),1e-30f));
            }
        } else if(hit) throughput=throughput*beer(incident,h.t);
        // In-scattering companion of a split first interface: only paths that scatter in the
        // camera's medium before the first surface belong to this start.
        if(scatterOnly && !scatterCount && !inMedium) break;
        if(!inMedium) {
            if(!hit) {
                V L;
                if(!scatterCount) L=skyRadiance(dir)+(sunDisc?keyRadiance(keyLight(),dir):gray(0.f));
                else {
                    bool unmatched=bent||entered;
                    L=(params.flags&SUN_ONLY)?gray(0.f):envRadiance(dir)*(envSampled && !unmatched?powerHeuristic(prevPdf,envPdf(dir)):1.f);
                    if(!media.current && (strict || keyVisible)) {
                        KeyLight k=keyLight();
                        L=L+keyRadiance(k,dir)*(unmatched?1.f:powerHeuristic(prevPdf,1.f/k.solid));
                    } else if(!media.current && unmatched && !(fromWater && exitState==1))
                        L=L+keyRadiance(keyLight(),dir)*sunShare;
                }
                V c=throughput*L*(scatters?gray(1.f):beer(media.current,openDepth(media.current)));
                radiance=radiance+c; diffuseRadiance=diffuseRadiance+c*share;
                break;
            }

            bool opaque=!transmissive(s.material) || (s.coverage>0.f && random01(seed)<s.coverage);
            if(!opaque) {
                if(thinFilm(s.material)) {
                    if(random01(seed)<filmInterface(dir,s.ng).fresnel) { dir=dir-s.ng*(2.f*dot3(dir,s.ng)); bent=true; exitState=2; }
                    else throughput=throughput*s.albedo;
                } else {
                    // The first dielectric event fixes the wavelength band of the path: at
                    // random in reference mode (one-sample spectral estimate), green in real time.
                    if(band<0) {
                        if(strict && (params.flags&DISPERSION)) {
                            band=min(2,int(random01(seed)*3.f));
                            throughput=throughput*vec(band==0?3.f:0.f,band==1?3.f:0.f,band==2?3.f:0.f);
                        } else band=1;
                    }
                    Boundary b=boundary(media,s.material,front);
                    Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,band,params.camera[C_TIME]);
                    if(random01(seed)<f.fresnel) { dir=f.reflected; bent=true; exitState=2; }
                    else {
                        V face=front?s.ng:-s.ng;
                        bool entering=!media.current && b.next.current, leaving=media.current && !b.next.current;
                        if(entering && !entered) { entered=true; entry=face; }
                        else if(leaving && entered && fabsf(dot3(face,entry))>.9999f) entered=false;
                        else {
                            bent=true;
                            exitState=exitState==0 && fromWater && leaving && kind(media.current)==3?1:2;
                        }
                        dir=f.refracted; media=b.next;
                        throughput=throughput*(f.eta*f.eta);  // camera paths transport radiance
                        eta2*=f.eta*f.eta;
                    }
                    if(strict) bent=true;    // reference shadow rays stop at every dielectric
                }
                direct=false;
                if(scatterCount) keyVisible=false;
                // Long specular chains (light trapped by total internal reflection).
                if(++chain>32) { if(random01(seed)>.8f) break; throughput=throughput*1.25f; }
                o=offsetPoint(s.point,s.ng,dir);
                continue;
            }
            if(kind(s.material)==5 && front) {
                float w=scatterCount && !(bent||entered)?powerHeuristic(prevPdf,emitterPdf(prevCell,prevPos,prevDir,s)):1.f;
                V c=throughput*s.emission*w;
                radiance=radiance+c; diffuseRadiance=diffuseRadiance+c*share;
            }
            p=s.point;
            vertex.medium=false;
            vertex.wo=-dir;
            vertex.bsdf=makeBsdf(s,vertex.wo);
            if(guideAlbedo && !scatterCount) *guideAlbedo=vec(sat(s.albedo.x+s.f0.x),sat(s.albedo.y+s.f0.y),sat(s.albedo.z+s.f0.z));
        }
        // The terminal segment ends at the next scattering event (its emission is already counted).
        if(last) break;
        // ---- next-event estimation at the scattering vertex
        bool split=demod && !scatterCount && direct && !inMedium;
        // continues: further scattering vertices follow. Either way one BSDF sample leaves this
        // vertex (at the cap it only collects emission), so light samples always use MIS weights.
        bool continues=(params.flags&GI) && scatterCount+1<maxScatter;
        Shadow jobs[3];
        int count=0;
        V ng=inMedium?gray(0.f):vertex.bsdf.ng;
        V origin=p;
        float mapped=0.f;
        KeyLight k=strict?keyLight():keyLightIn(media);
        if(!inMedium) {
            const Bsdf& m=vertex.bsdf;
            if(split) { demod->valid=true; demod->albedo=m.diffuse; }
            float nv=dot3(m.ns,vertex.wo);
            V c=gray(0.f);
            mapped=k.sun && !strict?photonCoverage(p):0.f;
            if(mapped>0.f) {
                // Caustic photons arrive along the (refracted) key-light direction they replace.
                c=diffuseBrdf(m,nv,fabsf(dot3(m.ns,k.dir)))*photonFilter(p,m.ng,gray(0.f),false)*(mapped*(1.f-m.translucency));
                if(split) demod->caustic=true;
            }
            // Optional artistic floor (off in reference mode) so sealed caves are not pure black.
            if(!scatterCount && !strict) c=c+diffuseIrradianceBrdf(m,nv)*vec(.80f,.90f,1.10f)*(PI*params.camera[C_AMBIENT]);
            c=throughput*c;
            radiance=radiance+c; diffuseRadiance=diffuseRadiance+c*(split?gray(1.f):share);
        }
        if(maximum(k.E)>1e-7f && !((params.flags&SUN_ONLY) && !k.sun)) {
            V wi=sampleCone(k.dir,k.cosMax,seed);
            BsdfEval e=evalScatter(vertex,wi);
            if(maximum(e.value)>0.f) {
                // L/pdf = (E/solid)/(1/solid). Through a dielectric inside the photon footprint
                // the photon map owns the diffuse lobe; the glossy lobe keeps this ray.
                float w=powerHeuristic(1.f/k.solid,e.pdf);
                V full=throughput*e.value*k.E*w, fullD=throughput*e.diffuse*k.E*w;
                V glassy=strict?full:throughput*(e.value-e.diffuse*mapped)*k.E;
                V glassyD=strict?fullD:throughput*e.diffuse*k.E*(1.f-mapped);
                if(!split) { fullD=full*share; glassyD=glassy*share; }
                jobs[count++]={inMedium?origin:offsetPoint(origin,ng,wi),wi,full,glassy,fullD,glassyD,k.bend,FAR_RAY,0.f};
            }
        }
        if(!(params.flags&(SUN_ONLY|NO_NEE))) {
            // Resampled importance sampling over four light candidates: one is chosen in proportion
            // to its unshadowed contribution (BSDF x radiance x geometry) and gets the single shadow
            // ray. Unbiased: W = mean(candidate weights) / target(chosen). The MIS weight against BSDF
            // sampling uses the candidate pdf on both sides, so the strategies still sum to one.
            V wi=gray(0.f),L=gray(0.f),target=gray(0.f),targetNg=gray(0.f);
            float distance=0.f,pdf=0.f,wsum=0.f,chosen=0.f;
            BsdfEval e{};
            #pragma unroll 1
            for(int r=0,candidates=scatterCount?1:4;r<candidates;++r) {
                V cwi,cL,ct,cn; float cd,cp;
                if(!sampleEmitter(p,seed,cwi,cd,cL,cp,ct,cn)) continue;
                BsdfEval ce=evalScatter(vertex,cwi);
                float goal=luminance(ce.value*cL);
                if(!(goal>0.f)) continue;
                float weight=goal/cp;
                wsum+=weight;
                if(random01(seed)*wsum<weight) { wi=cwi; L=cL; target=ct; targetNg=cn; distance=cd; pdf=cp; e=ce; chosen=goal; }
            }
            if(chosen>0.f) {
                {
                    float w=powerHeuristic(pdf,e.pdf)*wsum/((scatterCount?1.f:4.f)*chosen);
                    V c=throughput*e.value*L*w, d=split?throughput*e.diffuse*L*w:c*share;
                    // Visibility runs between the offset receiver and the sampled emitter point lifted
                    // off its surface, so an occluder right in front of the lamp is still found; the
                    // remainder of the true distance still counts for extinction.
                    V start=inMedium?origin:offsetPoint(origin,ng,wi);
                    V segment=offsetPoint(target,targetNg,-wi)-start;
                    float length=sqrtf(dot3(segment,segment));
                    if(length>1e-5f)
                        jobs[count++]={start,segment*(1.f/length),c,c,d,d,gray(0.f),length,fmaxf(0.f,distance-length)};
                }
            }
        }
        nee=skyNee && !scatterCount && !(params.flags&(SUN_ONLY|NO_NEE));
        if(nee) {
            V wi,L; float pdf;
            if(sampleEnv(seed,wi,L,pdf)) {
                BsdfEval e=evalScatter(vertex,wi);
                if(maximum(e.value)>0.f) {
                    float w=powerHeuristic(pdf,e.pdf)/pdf;
                    V c=throughput*e.value*L*w, d=split?throughput*e.diffuse*L*w:c*share;
                    jobs[count++]={inMedium?origin:offsetPoint(origin,ng,wi),wi,c,c,d,d,gray(0.f),FAR_RAY,0.f};
                }
            }
        }
        // From the second vertex on, trace only one queued estimate, chosen in proportion to
        // its unshadowed contribution. Every traced estimate then survives Russian roulette
        // with probability min(1, unshadowed contribution on screen / 0.04). Both steps divide
        // by their probability, so the estimator stays unbiased.
        int firstJob=0,lastJob=count;
        float jobScale=1.f;
        if(count>1 && scatterCount>0) {
            float w[3],total=0.f;
            for(int j=0;j<count;++j) { w[j]=luminance(jobs[j].clear)+luminance(jobs[j].glassy)+1e-20f; total+=w[j]; }
            float u=random01(seed)*total;
            int pick=0;
            while(pick<count-1 && u>=w[pick]) { u-=w[pick]; ++pick; }
            firstJob=pick; lastJob=pick+1; jobScale=total/w[pick];
        }
        float onScreen=currentExposure()*25.f;
        #pragma unroll 1
        for(int j=firstJob;j<lastJob;++j) {
            float keep=fminf(1.f,fmaxf(luminance(jobs[j].clear),luminance(jobs[j].glassy))*jobScale*onScreen);
            if(!(keep>0.f) || random01(seed)>=keep) continue;
            bool crossed;
            V T=shadowRay(jobs[j].origin,jobs[j].dir,jobs[j].limit,jobs[j].extra,media,jobs[j].bend,crossed,seed)*(jobScale/keep);
            radiance=radiance+(crossed?jobs[j].glassy:jobs[j].clear)*T;
            diffuseRadiance=diffuseRadiance+(crossed?jobs[j].glassyD:jobs[j].clearD)*T;
        }
        // Neural radiance cache, after this vertex's next-event estimation.
        if(nrc && !inMedium) {
            NrcRecord* store=static_cast<NrcRecord*>(params.nrcRecords);
            const V n=vertex.bsdf.ns, w=vertex.wo;
            // Reflectance factorization: the cache stores outgoing radiance / reflectance, and the
            // texture detail comes back from the actual material here.
            V reflect=vertex.bsdf.diffuse+specularAlbedo(vertex.bsdf.f0,sqrtf(vertex.bsdf.alpha),fabsf(dot3(n,w)));
            reflect=vec(fmaxf(reflect.x,.02f),fmaxf(reflect.y,.02f),fmaxf(reflect.z,.02f));
            const V weight=throughput*reflect;
            if((nrc==2 || nrc==3) && scatterCount==1 && continues) {
                // Direct light here was just estimated exactly (NEE, MIS weights as if the path went
                // on); the cache supplies the indirect remainder.
                unsigned slot=atomicAdd(params.nrcQueryCount,1u);
                if(slot<NRC_QUERY_CAPACITY && nrc==3) {
                    NrcQuery q;
                    q.p[0]=p.x; q.p[1]=p.y; q.p[2]=p.z; q.n[0]=n.x; q.n[1]=n.y; q.n[2]=n.z;
                    q.w[0]=w.x; q.w[1]=w.y; q.w[2]=w.z;
                    q.weight[0]=weight.x; q.weight[1]=weight.y; q.weight[2]=weight.z;
                    q.pixel=pixel;
                    static_cast<NrcQuery*>(params.nrcQueries)[slot]=q;
                    frozen=true; imageRadiance=radiance; imageDiffuse=diffuseRadiance;
                } else if(slot<NRC_QUERY_CAPACITY) {
                    NrcQuery q;
                    q.p[0]=p.x; q.p[1]=p.y; q.p[2]=p.z; q.n[0]=n.x; q.n[1]=n.y; q.n[2]=n.z;
                    q.w[0]=w.x; q.w[1]=w.y; q.w[2]=w.z;
                    q.weight[0]=weight.x; q.weight[1]=weight.y; q.weight[2]=weight.z;
                    q.pixel=pixel;
                    static_cast<NrcQuery*>(params.nrcQueries)[slot]=q;
                    break;
                }
            }
            if((nrc==1 || nrc==3) && scatterCount==1 && continues && recorded<4) {
                unsigned slot=atomicAdd(params.nrcCount,1u);
                if(slot<NRC_CAPACITY) {
                    NrcRecord r;
                    r.p[0]=p.x; r.p[1]=p.y; r.p[2]=p.z; r.n[0]=n.x; r.n[1]=n.y; r.n[2]=n.z;
                    r.w[0]=w.x; r.w[1]=w.y; r.w[2]=w.z;
                    r.throughput[0]=weight.x; r.throughput[1]=weight.y; r.throughput[2]=weight.z;
                    r.target[0]=radiance.x; r.target[1]=radiance.y; r.target[2]=radiance.z;
                    store[slot]=r;
                    records[recorded++]=slot;
                }
            }
        }
        // ---- continue the path
        ++scatterCount;
        last=!continues;
        fromWater=!strict && kind(media.current)==3; exitState=0;
        V wi;
        if(inMedium) {
            wi=sampleHenyeyGreenstein(dir,vertex.g,seed);
            prevPdf=henyeyGreenstein(dot3(dir,wi),vertex.g);
            sunShare=gray(1.f);
        } else {
            if(!sampleBsdf(vertex.bsdf,vertex.wo,seed,wi)) break;
            BsdfEval e=evalBsdf(vertex.bsdf,vertex.wo,wi);
            if(!(e.pdf>0.f) || maximum(e.value)<=0.f) break;
            throughput=throughput*e.value*(1.f/e.pdf);
            prevPdf=e.pdf;
            if(split) share=ratio3(e.diffuse,e.value);
            sunShare=gray(1.f)-ratio3(e.diffuse,e.value)*mapped;
        }
        if(scatterCount>=2) {
            // Roulette on the radiometric throughput, without the eta^2 radiance scaling.
            float survive=clampf(maximum(throughput)/eta2,.20f,.86f);
            if(random01(seed)>survive) break;
            throughput=throughput/survive;
        }
        prevPos=p; prevDir=wi; prevCell=params.flags&NO_NEE?-1:lightCellOf(p);
        envSampled=nee; keyVisible=true; bent=false; entered=false; chain=0; direct=false;
        dir=wi;
        o=inMedium?p:offsetPoint(p,ng,dir);
    }
    if(demod) demod->diffuse=frozen?imageDiffuse:diffuseRadiance;
    // Training targets: radiance that arrived after each recorded vertex, divided by the
    // throughput there = a one-sample estimate of the radiance leaving that vertex.
    NrcRecord* store=static_cast<NrcRecord*>(params.nrcRecords);
    for(int k=0;k<recorded;++k) {
        NrcRecord& r=store[records[k]];
        float end[3]={radiance.x,radiance.y,radiance.z};
        for(int c=0;c<3;++c) r.target[c]=r.throughput[c]>1e-6f?(end[c]-r.target[c])/r.throughput[c]:0.f;
        if(!(r.throughput[0]>1e-6f && r.throughput[1]>1e-6f && r.throughput[2]>1e-6f)) r.throughput[0]=r.throughput[1]=r.throughput[2]=0.f;
    }
    return frozen?imageRadiance:radiance;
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
    if(params.dlssOn) return;   // DLSS gets its own motion vectors (writeDlss)
    float px=0.f,py=0.f;
    bool ok=previousPixel(world,direction,px,py);
    if(params.motion) params.motion[at]=four(vec(px,py,gloss),ok?1.f:0.f);
    if(params.flow) {
        params.flow[2*at]=ok?id.x+.5f-px:0.f;
        params.flow[2*at+1]=ok?id.y+.5f-py:0.f;
    }
    if(params.normalGuide) params.normalGuide[at]=four(normal,0.f);
}
// DLSS Ray Reconstruction inputs: raw radiance, guides, and motion from the jittered sample to
// its unjittered position in the previous frame (render pixels).
SG void writeDlss(uint3 id,int at,float jx,float jy,V world,bool direction,V color,V diffuse,V specular,V normal,
                  float roughness,float depth,float alpha) {
    if(!params.dlssOn) return;
    float px=0.f,py=0.f;
    bool ok=previousPixel(world,direction,px,py);
    const int x=int(id.x), y=int(id.y);
    surf2Dwrite(make_float4(color.x,color.y,color.z,alpha),params.dlssSurface[0],x*16,y);
    surf2Dwrite(make_float4(diffuse.x,diffuse.y,diffuse.z,1.f),params.dlssSurface[1],x*16,y);
    surf2Dwrite(make_float4(specular.x,specular.y,specular.z,1.f),params.dlssSurface[2],x*16,y);
    surf2Dwrite(make_float4(normal.x,normal.y,normal.z,roughness),params.dlssSurface[3],x*16,y);
    surf2Dwrite(depth,params.dlssSurface[4],x*4,y);
    surf2Dwrite(make_float2(ok?px-(id.x+jx):0.f,ok?py-(id.y+jy):0.f),params.dlssSurface[5],x*8,y);
}
// Camera path starts after the primary hit. All of them run through one walk() site.
struct Start { V origin,dir,weight; Media media; int band; bool guide,skyNee,traced,demod,noSun,scatterOnly; };
extern "C" __global__ void __raygen__camera() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    unsigned seed=hash32(at^hash32(unsigned(params.frame)+0x548de12u));
    const bool reference=params.flags&REFERENCE;
    float jx=reference?random01(seed):params.dlssOn?params.jitter[0]:.5f;
    float jy=reference?random01(seed):params.dlssOn?params.jitter[1]:.5f;
    V eye=cameraOrigin(),dir=rayDirection(params.camera,id.x+jx,id.y+jy);
    float radius=params.camera[C_RADIUS]>0.f?params.camera[C_RADIUS]:FAR_RAY;
    Hit h=trace(eye,dir,radius*1.75f);
    Media medium={params.camera[C_UNDERWATER]>.5f?3u:0u,0u};
    V sigmaS,sigmaT; float g;
    bool cameraScatters=scatteringMedium(medium.current,sigmaS,sigmaT,g);
    if(h.t<0.f && !cameraScatters) {
        // Vanilla keeps drawing its own sky (clouds, celestial sprites) unless an HDRI replaces it.
        const V sky=skyRadiance(dir)+keyRadiance(keyLight(),dir);
        const float skyAlpha=params.hdri?1.f:0.f;
        if(!params.dlssOn) {
            params.sample[at]=four(sky,skyAlpha);
            params.guide[at]={0,0,0,0};
            params.lighting[at]={0,0,0,0};
            params.reflectance[at]={0,0,0,0};
        }
        writeMotion(id,at,dir,true,0.f,-dir);
        if(params.compositeDepth) params.compositeDepth[at]=1e4f;
        if(params.albedo) params.albedo[at]=four(gray(1.f),params.hdri?1.f:0.f);
        writeDlss(id,at,jx,jy,dir,true,sky,gray(0.f),gray(0.f),-dir,1.f,1e4f,skyAlpha);
        return;
    }
    bool hitSomething=h.t>=0.f;
    Surface first;
    if(hitSomething) first=unpack(h,eye,dir);
    V result=gray(0.f);
    V guideAlbedo=hitSomething?first.albedo:gray(1.f);
    int maxScatter=reference?(1<<20):max(1,min(12,params.bounces));
    Start starts[4];
    int count=0;
    // The deterministic interface split needs a pure dielectric hit; glass frame texels take the
    // stochastic path. A scattering camera medium (under water, haze) is split too: both branches
    // start at the interface and carry the transmittance of the first segment, and one more start
    // (scatterOnly) follows the camera ray only if it scatters before the interface. A coin flip
    // between reflection and refraction here made the whole view through the surface noise.
    // Reference mode takes the stochastic interface instead: its band is fixed at this first
    // dielectric event and kept for the whole path (no green-only first refraction).
    bool glassy=hitSomething && dielectric(first.material) && first.coverage<=0.f && !reference;
    float virtualScale=1.f, slabDepth=0.f;
    Boundary b{};
    Demod demod{gray(0.f),gray(0.f),false,false};
    GuideSurface behind{};
    if(!glassy) starts[count++]={eye,dir,gray(1.f),medium,-1,false,true,true,true};
    else {
        bool front=dot3(dir,first.ng)<0.f;
        b=boundary(medium,first.material,front);
        Interface green=interfaceAt(dir,first.ng,first.point,first.material,b,1,params.camera[C_TIME]);
        const V through=cameraScatters?mediumTransmittance(medium.current,h.t):beer(b.from,h.t);
        // Denoiser guides follow the stronger branch: the mirror image above 50% reflectance (grazing
        // views, total internal reflection), otherwise what is seen through the interface. Through a
        // single water surface the image of a point at distance d behind it appears at about d*ni/nt.
        const bool mirror=green.fresnel>.5f;
        if(kind(first.material)==3 && !mirror) virtualScale=green.eta;
        // Split bands only where glass acts as a prism. A parallel slab (panes, walls of
        // glass blocks) re-collimates every band, and water's dn ~ .006 is invisible.
        bool split=(params.flags&DISPERSION) && kind(first.material)!=3 && green.fresnel<1.f;
        // Parallel slab (pane, wall of glass blocks, ice sheet) entered from the camera's medium: the
        // exit face is probed once and the whole slab is resolved in closed form, internal reflections
        // and absorption included: T = (1-F1)(1-F2)a / (1 - F1 F2 a^2), R = F1 + (1-F1)^2 F2 a^2 / (1 - F1 F2 a^2)
        // with a = exp(-sigma * path inside). The transmitted walk starts behind the slab. Before, the
        // refracted walk tossed a coin at the exit face: in the ~5% of frames that chose the internal
        // reflection a pixel showed a different surface, radiance and denoiser guides alike, which is
        // the speckle seen through glass. Only the lateral offset of the weak repeated images is dropped.
        bool slab=false;
        V slabR=gray(0.f),slabT=gray(0.f),slabOrigin=gray(0.f),slabDir=gray(0.f);
        Media slabMedia{};
        if(kind(first.material)!=3 && green.fresnel<1.f && (front || split)) {
            V inside=offsetPoint(first.point,first.ng,green.refracted);
            Hit exit=trace(inside,green.refracted,8.f);
            if(exit.t>0.f) {
                Surface back=unpack(exit,inside,green.refracted);
                if(fabsf(dot3(back.ng,first.ng))>.9999f) {
                    split=false;
                    Boundary bo=boundary(b.next,back.material,dot3(green.refracted,back.ng)<0.f);
                    if(front && dielectric(back.material) && back.coverage<=0.f &&
                       bo.to==medium.current && bo.next.current==medium.current && !bo.next.outer) {
                        Interface out=interfaceAt(green.refracted,back.ng,back.point,back.material,bo,1,params.camera[C_TIME]);
                        if(out.fresnel<1.f) {
                            V a=beer(b.next.current,exit.t);
                            float f1=green.fresnel,f2=out.fresnel, scale=green.eta*green.eta*out.eta*out.eta;
                            V d=gray(1.f)-a*a*(f1*f2);
                            slabT=vec(a.x/d.x,a.y/d.y,a.z/d.z)*((1.f-f1)*(1.f-f2)*scale);
                            slabR=gray(f1)+vec(a.x*a.x/d.x,a.y*a.y/d.y,a.z*a.z/d.z)*((1.f-f1)*(1.f-f1)*f2);
                            slabOrigin=offsetPoint(back.point,back.ng,out.refracted);
                            slabDir=out.refracted; slabMedia=bo.next;
                            slabDepth=exit.t;
                            slab=true;
                        }
                    }
                }
            }
        }
        // Deterministically split this first interface. Tiny Fresnel probabilities
        // no longer produce rare, very bright reflections while the camera moves.
        V fresnel=slab?slabR:gray(green.fresnel);
        Interface bands[3];
        bands[1]=green;
        if(split) for(int k=0;k<3;k+=2) {
            bands[k]=interfaceAt(dir,first.ng,first.point,first.material,b,k,params.camera[C_TIME]);
            if(k==0) fresnel.x=bands[k].fresnel; else fresnel.z=bands[k].fresnel;
        }
        // Sun glitter (real time): water's capillary roughness spreads the sun's mirror image into
        // a glossy highlight, evaluated here by next-event estimation, instead of one reflected ray
        // per pixel hitting or missing the 0.27 degree disc (single-pixel sparkles while waves move).
        bool glitter=!reference && kind(first.material)==3 && front && !medium.current;
        if(glitter) {
            KeyLight k=keyLight();
            V n=unit(green.reflected-dir), v=-dir, l=k.dir, hh=unit(l+v);
            float nl=dot3(n,l), nv=dot3(n,v);
            if(k.sun && maximum(k.E)>0.f && nl>0.f && nv>0.f) {
                const float a2=.05f*.05f*.05f*.05f;
                V spec=schlick(gray(.02f),sat(dot3(v,hh)))*(ggxD(sat(dot3(n,hh)),a2)*smithVis(nl,nv,a2)*nl);
                // Same unbiased roulette as other shadow rays: away from the highlight the ray is rare.
                float keep=fminf(1.f,luminance(spec*k.E)*currentExposure()*25.f);
                if(keep>0.f && random01(seed)<keep) {
                    bool crossed;
                    V T=shadowRay(offsetPoint(first.point,first.ng,l),l,FAR_RAY,0.f,medium,gray(0.f),crossed,seed);
                    result=result+spec*k.E*T*through*(1.f/keep);
                }
            }
        }
        starts[count++]={offsetPoint(first.point,first.ng,green.reflected),green.reflected,fresnel*through,
                         {b.from,medium.outer},reference?-1:1,mirror,true,false,false,glitter};
        // A prism refracts each band differently: one band per frame, chosen at random (weight 3 on
        // its channel), keeps two walks per glass pixel instead of four; frames and the denoiser
        // average the colour noise.
        int k=split?min(2,int(random01(seed)*3.f)):1;
        if(slab) starts[count++]={slabOrigin,slabDir,slabT*through,slabMedia,reference?-1:1,!mirror,true,false,false};
        else if(bands[k].fresnel<1.f)
            starts[count++]={offsetPoint(first.point,first.ng,bands[k].refracted),bands[k].refracted,
                             (split?vec(k==0?3.f:0.f,k==1?3.f:0.f,k==2?3.f:0.f):gray(1.f))*through*((1.f-bands[k].fresnel)*bands[k].eta*bands[k].eta),
                             b.next,split?k:(reference?-1:1),!mirror,true,false,false};
        if(cameraScatters) starts[count++]={eye,dir,gray(1.f),medium,-1,false,true,true,false,false,true};
    }
    // Neural radiance cache: ~1/24 of the pixels trace full training paths each frame (a different
    // subset every frame); the rest stop at their second vertex once the cache is warm.
    int nrc=0;
    const bool nrcWarm=params.nrcReady && params.nrcValid && *params.nrcValid>=200000u;
    if((params.flags&NRC) && !reference && params.nrcParams && maxScatter>=3)
        nrc=hash32(unsigned(at)*9781u^unsigned(params.frame)*6271u)%24u==0u?1:nrcWarm?2:0;
    #pragma unroll 1
    for(int j=0;j<count;++j) {
        const Start& s=starts[j];
        // Cache queries only from the main path of a pixel (weight 1, one query per pixel).
        result=result+s.weight*walk(s.origin,s.dir,h,s.traced,s.media,s.band,seed,maxScatter,
                                    s.guide && params.albedo?&guideAlbedo:nullptr,s.skyNee,s.demod?&demod:nullptr,
                                    s.demod?(nrc==1?(nrcWarm?3:1):nrc):(nrc==1?1:0),s.guide && s.skyNee && params.dlssOn?&behind:nullptr,unsigned(at),
                                    !s.noSun,s.scatterOnly);
    }
    float coverage=1.f, distance=0.f, guideClass=1.f, gloss=1.f;
    V normal=-dir, point=dir;
    if(hitSomething) {
        V travel=dir*h.t;
        float edge=fmaxf(fabsf(travel.x),fmaxf(fabsf(travel.z),fabsf(travel.y)));
        float fade=sat((radius-edge)/fmaxf(4.f,radius*.42f));
        coverage=fade*fade*(3.f-2.f*fade);
        normal=dot3(dir,first.ng)<0.f?first.ng:-first.ng;
        guideClass=kind(first.material)==3?2.f:dielectric(first.material)?1.5f:1.f;
        distance=h.t;
        point=first.point;
        gloss=dielectric(first.material)?1.f:1.f-sqrtf(first.alpha);
    }
    if(params.albedo) params.albedo[at]=four(guideAlbedo,coverage);
    // Demodulation: the first surface's diffuse illumination is stored divided by its albedo
    // (channels with almost no diffuse albedo stay in the remainder, as do emission,
    // reflections and everything seen through glass or water).
    V other=finite3(result), lighting=gray(0.f), albedo=gray(0.f);
    if(demod.valid) {
        V a=demod.albedo, d=finite3(demod.diffuse);
        V mask=vec(a.x>=.02f?1.f:0.f,a.y>=.02f?1.f:0.f,a.z>=.02f?1.f:0.f);
        albedo=a*mask;
        other=other-d*mask;
        lighting=vec(mask.x>0.f?d.x/a.x:0.f,mask.y>0.f?d.y/a.y:0.f,mask.z>0.f?d.z/a.z:0.f);
    }
    if(!params.dlssOn) {
        // Classic temporal resolve inputs (with DLSS only its own surfaces are consumed).
        params.sample[at]=four(other,coverage);
        params.lighting[at]=four(lighting,demod.valid?(demod.caustic?2.f:1.f):0.f);
        params.reflectance[at]=four(albedo,0.f);
        params.guide[at]=four(normal*guideClass,distance);
    }
    writeMotion(id,at,point,!hitSomething,gloss,normal);
    // The composite is depth-tested against vanilla's depth buffer with the FIRST surface (glass and
    // water surfaces included), so geometry the tracer has not received yet is not painted over.
    if(params.compositeDepth) params.compositeDepth[at]=hitSomething?h.t*dot3(dir,read3(params.camera+3)):1e4f;
    if(params.dlssOn) {
        // Guides come from the first surface itself (deterministic per pixel, even when the camera
        // ray scattered in water first). Through clear glass or water they describe the surface seen
        // behind it, placed at its virtual position along the camera ray.
        // Mostly opaque texels of glass (frames of stained glass) are shaded as opaque surfaces.
        bool glass=hitSomething && dielectric(first.material) && first.coverage<.5f;
        V gNormal=normal, gPoint=point, diffuse=gray(0.f), f0=gray(0.f);
        float rough=1.f, distance=hitSomething?h.t:0.f;
        // Water is included: describing its surface as a rough mirror (roughness 0.5, no albedo) told
        // the reconstruction that everything seen through it is blurry lighting, and it blurred it.
        if(glass && behind.valid) {
            gNormal=dot3(behind.normal,dir)<0.f?behind.normal:-behind.normal;
            diffuse=behind.albedo; f0=behind.f0; rough=sqrtf(behind.alpha);
            distance=h.t+slabDepth+behind.distance*virtualScale;
            gPoint=eye+dir*distance;
        } else if(glass) {
            // Nothing opaque behind it (sky, deep water): a smooth dielectric mirror.
            f0=gray(kind(first.material)==3?.02f:.04f); rough=kind(first.material)==3?.05f:.02f;
        } else if(hitSomething) {
            // Ray Reconstruction wants the normal the BRDF was shaded with (normal maps included).
            Bsdf m=makeBsdf(first,-dir);
            diffuse=m.diffuse; f0=first.f0; rough=sqrtf(first.alpha); gNormal=m.ns;
        }
        float nv=fabsf(dot3(dir,gNormal));
        float depth=hitSomething?distance*dot3(dir,read3(params.camera+3)):1e4f;
        float limit=64.f/currentExposure();
        V shown=finite3(result);
        shown=vec(fminf(shown.x,limit),fminf(shown.y,limit),fminf(shown.z,limit));
        writeDlss(id,at,jx,jy,gPoint,!hitSomething,shown,diffuse,hitSomething?specularAlbedo(f0,rough,nv):gray(0.f),
                  gNormal,rough,depth,coverage);
    }
}

// ------------------------------------------------------------- Exposure and output
SG float exposureValue() { return currentExposure(); }
// Display pixel (x,y) of an ow x oh output: the nearest first-hit depth around the render pixel it
// shows (3x3), so jittered and upscaled silhouettes never fall behind vanilla's copy of the same edge.
SG void writeOutputDepth(int at,unsigned x,unsigned y,int ow,int oh) {
    if(!params.outputDepth || !params.compositeDepth) return;
    int rx=min(params.width-1,int((x+.5f)*params.width/float(ow))), ry=min(params.height-1,int((y+.5f)*params.height/float(oh)));
    float z=1e4f;
    for(int dy=-1;dy<=1;++dy) for(int dx=-1;dx<=1;++dx) {
        int sx=min(params.width-1,max(0,rx+dx)), sy=min(params.height-1,max(0,ry+dy));
        z=fminf(z,params.compositeDepth[sy*params.width+sx]);
    }
    params.outputDepth[at]=z;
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
// Center-weighted log-luminance histogram over a sparse 1/16 pixel subset of a width x height image.
SG void meter(uint3 id,V c,int width,int height) {
    if(!params.histogram || (id.x&3u) || (id.y&3u)) return;
    float ev=log2f(fmaxf(luminance(c),1e-7f));
    int bin=min(EXPOSURE_BINS-1,max(0,int((ev+16.f)*(EXPOSURE_BINS/20.f))));
    float cx=(id.x+.5f)/width-.5f, cy=(id.y+.5f)/height-.5f;
    atomicAdd(params.histogram+bin,cx*cx+cy*cy<.09f?3u:1u);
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
        params.output[at]=displayColor(mean,current.w);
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
    if(params.historyValid && mv.w>0.f) {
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
    meter(id,combined,params.width,params.height);
    // Diagnostics: mean temporal history length over the metered pixels.
    if(params.histogram && !(id.x&3u) && !(id.y&3u)) {
        atomicAdd(params.histogram+EXPOSURE_BINS,unsigned(demodulated?countL:countO));
        atomicAdd(params.histogram+EXPOSURE_BINS+1,1u);
    }
    params.history[at]=four(other,countO);
    params.lightingHistory[at]=four(light,demodulated?countL:0.f);
    // The OptiX denoiser works in half precision: radiance far above display white (the
    // sun disc is ~6.6e4, its glints and refractions too) overflows it into flat blocks.
    // Clamp only its input, at 64x the current white point; history stays unclamped.
    V shown=combined;
    if(params.flags&DENOISE) {
        float limit=64.f/currentExposure();
        shown=vec(fminf(shown.x,limit),fminf(shown.y,limit),fminf(shown.z,limit));
    }
    params.resolved[at]=four(shown,countO);
    if(!(params.flags&DENOISE)) { params.output[at]=displayColor(combined,current.w); writeOutputDepth(at,id.x,id.y,params.width,params.height); }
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
    if(params.dlssOutput) {
        // Display-size DLSS result; DLSS upscales the vanilla-blend alpha together with the colour.
        int at=id.y*params.outWidth+id.x;
        float4 c=tex2D<float4>(params.dlssOutput,id.x+.5f,id.y+.5f);
        // Exposure follows the reconstructed image: the log-average of noisy input samples drops
        // with their noise, so metering the input would change exposure with the noise level.
        meter(id,vec(c.x,c.y,c.z),params.outWidth,params.outHeight);
        params.output[at]=displayColor(vec(c.x,c.y,c.z),sat(c.w));
        writeOutputDepth(at,id.x,id.y,params.outWidth,params.outHeight);
        return;
    }
    int at=id.y*params.width+id.x;
    params.output[at]=displayColor(color3(params.denoised[at]),params.albedo[at].w);
    writeOutputDepth(at,id.x,id.y,params.width,params.height);
}
