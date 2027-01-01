#pragma once
#include "material_address.h"
// Scene access shared by the GPU programs (pathtrace.cu) and the CPU workers of the offline renderer:
// `params` is the OptiX launch parameter block on the GPU and a host Params with host pointers on the CPU.
// OptiX-only programs (trace, hit programs, table builders) are compiled with SPECTRALGI_OPTIX.
#define SG_GRAPHICS
#include "graphics_eval.cuh"
#include "bsdf.cuh"
#include "sea/breakers.cuh"
#include "rain_glass.cuh"
#include "diffusion.cuh"
#include "dome.cuh"
#include "atmosphere/glow.cuh"
#include "atmosphere/stars.cuh"
#include "mist.cuh"
#include "transport/aquatic.cuh"
#include "transport/bubbles.cuh"
// SUN_ONLY: analytic optics tests. REFERENCE: progressive unbiased accumulation.
// NO_NEE: emitters and sky reached by BSDF sampling only (MIS consistency test).
constexpr int GI=1, CAUSTICS=2, DISPERSION=4, DENOISE=8, SUN_ONLY=16, REFERENCE=32, NO_NEE=64, NRC=128, RESTIR=256, RESTIR_GI=512;
constexpr float FAR_RAY=320.f;
constexpr float PHOTON_SPAN=36.f;
constexpr float FILM_IOR=1.45f;

struct Hit { float t; unsigned primitive,instance,uv; };
// ng: geometric normal by winding. ns: shading normal on the same side. albedo is the
// diffuse colour for opaque surfaces and the transmission filter for thin films.
struct Surface {
    V point,ng,ns,albedo,f0,emission;
    float alpha;
    SurfaceLayer layer;
    float coverage;
    float boundaryAlpha; // independent of the opaque coating on partially covered panes
    unsigned material,instance,quad,contact;
    unsigned char metal,coat,tag,pores;
    unsigned char displaced:1;
    unsigned char upperTriangle:1;
    unsigned char pigment:5;
    unsigned char leaf:1;      // foliage texel: ns is the leaf's own plane (leafNormal), the BSDF sides follow it (bsdf.cuh)
};
// On a clear or stained pane, coat marks a local water cap. Only
// tinted glass has an opaque frame with its own surface coat.
SG bool paneWater(const Surface& s) {
    return s.coat && (kind(s.material)==1 || kind(s.material)==2) && s.material!=TINTED_GLASS;
}
SG bool sampledBoundary(const Surface& s) { return s.boundaryAlpha>0.f || paneWater(s); }
SG rough::Exit sampleBand(V dir,const Surface& s,Boundary b,int band,unsigned seed,bool light) {
    const float ni=indexOf(b.from,band),nt=indexOf(b.to,band);
    if(paneWater(s)) return rainGlass::sample(dir,s.ng,s.ns,ni,nt,indexOf(3u,band),light,seed);
    return rough::sample(dir,dot3(dir,s.ng)<0.f?s.ng:-s.ng,s.boundaryAlpha,ni,nt,seed);
}
// Instance visibility: terrain has every bit; entity sections (real time: animated mobs, players, held items) only
// VIS_SECONDARY, so the real-time camera rays (mask VIS_PRIMARY) pass through them (vanilla rasterizes entities on
// top) while shadows, reflections, indirect light and held lights see them. Offline rays use 255 (all visible).
// VIS_LOOK (a ray-mask bit only, every terrain instance has it): rays that LOOK at the scene - the camera ray and its
// chain through dielectrics before the first scattering vertex, and connections to the camera. They see foliage as
// vanilla draws it; every other ray (light transport: shadows, bounces, light paths) sees the foliage light model
// (foliageTested). RAY_LIGHT is the mask of those.
constexpr unsigned VIS_PRIMARY=1u, VIS_SECONDARY=2u, VIS_LOOK=4u, RAY_LIGHT=255u&~VIS_LOOK;
// Exact mask used only by medium probes. A missing interface under
// a boat says nothing about water at a point metres below the hull.
constexpr unsigned RAY_PROBE=VIS_PRIMARY|VIS_SECONDARY;
// Material bit of kind-4 cutouts: leaf blocks (fancy leaves; Materials.java). kind() is unchanged (low byte).
constexpr unsigned FOLIAGE=1u<<8;
// Flags on foliage cutouts. LEAF_MESH describes actual geometry, LEAF_MAP the surface response.
// A cube with a high-resolution normal map can still use paired-face visibility.
constexpr unsigned LEAF_MESH=1u<<9, LEAF_MAP=1u<<10;
SG bool canopy(unsigned m) { return (m&0x7ffu)==(FOLIAGE|4u); }
// Foliage light model. A fancy leaf block is drawn as a cube whose six faces each carry the leaf texture; a light ray
// through it crossed two of them, so a canopy n blocks deep let through h^(2n) of the light (h ~ .35, the texture's hole
// fraction): 2 blocks deep ~1.5%, practically no sun flecks, near-black tree shadows. Light rays now test ONE face per
// block crossing - one layer of foliage per block (h^n: ~12% through 2 blocks) - so the holes of that face are the gaps
// the sun shines through: flecks, rounded by the sun disc's penumbra where the canopy is high. The face is chosen by a
// rule that does not depend on the ray's direction (the lower id of the entry and exit faces of the line through the
// cube), so visibility stays symmetric (bidirectional integrators connect from either end). Camera rays (VIS_LOOK) keep
// testing every face (the real-time primary filters subpixel foliage). o, d: ray in section-local space; t: the hit;
// limit: the segment's full length (>= 1e18: unbounded).
// A segment that starts or ends INSIDE the block (a light sample or bounce leaving a leaf face through its own block,
// translucency) crosses exactly one face of it, and that face counts: the block is still one layer of foliage. Without
// this the block a ray started in was free, and the underside of every one-layer canopy got almost the full sun through
// translucency - brighter than the sunlit top (white leaf undersides). Both ends of such a connection see the same face.
SG bool foliageTested(const Quad& q,V o,V d,float t,float limit) {
    if (q.material&LEAF_MESH) return true;
    const V a=vec(q.v[0].x,q.v[0].y,q.v[0].z), b=vec(q.v[1].x,q.v[1].y,q.v[1].z), c=vec(q.v[2].x,q.v[2].y,q.v[2].z);
    const V n=cross3(b-a,c-a);
    const float an[3]={fabsf(n.x),fabsf(n.y),fabsf(n.z)}, nn[3]={n.x,n.y,n.z};
    const int axis=an[0]>=an[1]&&an[0]>=an[2]?0:an[1]>=an[2]?1:2;
    const V p=o+d*t;
    const float pc[3]={p.x,p.y,p.z}, oc[3]={o.x,o.y,o.z}, dc[3]={d.x,d.y,d.z};
    // the leaf block behind the face (the winding normal points out of it); faces of non-cube foliage are always tested
    float lo[3];
    for(int k=0;k<3;++k) lo[k]=floorf(k==axis?pc[k]-(nn[k]>0.f?.5f:-.5f):pc[k]);
    if(fabsf(pc[axis]-roundf(pc[axis]))>1e-3f) return true;
    auto inside=[&](V x) { return x.x>lo[0]-1e-6f && x.x<lo[0]+1.f+1e-6f && x.y>lo[1]-1e-6f && x.y<lo[1]+1.f+1e-6f &&
                                  x.z>lo[2]-1e-6f && x.z<lo[2]+1.f+1e-6f; };
    if(inside(o) || (limit<1e18f && inside(o+d*limit))) return true;
    int inId=-1, outId=-1; float tIn=-1e30f, tOut=1e30f;
    for(int k=0;k<3;++k) {
        if(fabsf(dc[k])<1e-12f) { if(oc[k]<lo[k] || oc[k]>lo[k]+1.f) return true; continue; }
        const float inv=1.f/dc[k], t0=(lo[k]-oc[k])*inv, t1=(lo[k]+1.f-oc[k])*inv;
        const float tn=fminf(t0,t1), tf=fmaxf(t0,t1);
        if(tn>tIn) { tIn=tn; inId=2*k+(dc[k]>0.f?0:1); }
        if(tf<tOut) { tOut=tf; outId=2*k+(dc[k]>0.f?1:0); }
    }
    if(inId<0 || outId<0) return true;
    const int here=2*axis+(nn[axis]>0.f?1:0);
    return here==min(inId,outId);
}
#ifdef SPECTRALGI_OPTIX
// One traversal per ray and no closest-hit or miss program: the hit is read from the hit object (optixTraverse).
// sort (a constant at every call site): shader execution reordering. The thread is regrouped with the threads whose
// rays ended the same way (miss, or the kind of material hit) before the caller shades the hit, so a warp runs one
// shading branch instead of all of them. The hint is all there is to sort by (one hit group for every triangle).
// Walk pass, coast / lake / hall at 853x533 on an RTX 5060: 9.1 / 5.3 / 3.1 ms without, 3.6 / 2.6 / 1.8 ms with it
// (SPECTRALGI_SER=0 turns it off). A GPU without the feature runs the threads in their old order.
SG Hit trace(V o,V d,float limit=FAR_RAY,unsigned flags=OPTIX_RAY_FLAG_NONE,unsigned mask=RAY_LIGHT,bool sort=false) {
    Hit h={-1.f,0,0,__float_as_uint(limit)};
    if(!params.scene) return h;
    unsigned length=h.uv;                       // payload: the ray's length for the any-hit program
    // GAS records differ only in their any-hit flags. All of them address the same hit program.
    optixTraverse(params.scene,o,d,TRACE_NEAR,limit,0.f,mask,flags,0,0,0,length);
    if(optixHitObjectIsHit()) {
        h.t=optixHitObjectGetRayTmax();
        h.primitive=optixHitObjectGetPrimitiveIndex();
        h.instance=optixHitObjectGetInstanceId();
        h.uv=__float2uint_rn(sat(__uint_as_float(optixHitObjectGetAttribute_0()))*65535.f) |
            (__float2uint_rn(sat(__uint_as_float(optixHitObjectGetAttribute_1()))*65535.f)<<16);
    }
    if(sort && !params.serOff) optixReorder(h.t<0.f?0u:1u+min(kind(params.sections[h.instance][h.primitive>>1].material),6u),3u);
    return h;
}
#endif
SG int atlasIndex(float u,float v) {
    int x=min(params.atlasWidth-1,max(0,int(u*params.atlasWidth)));
    // Rows per unit v: the block atlas; offline snapshots append entity textures below it (v > 1).
    const int rows=params.atlasUvHeight>0?params.atlasUvHeight:params.atlasHeight;
    int y=min(params.atlasHeight-1,max(0,int(v*rows)));
    return y*params.atlasWidth+x;
}
SG unsigned specTexel(int at) {
    return materialPage::read(params.specAtlas,unsigned(at),params.materialLayout,1u);
}
SG unsigned normalTexel(int at) {
    return materialPage::read(params.normalAtlas,unsigned(at),params.materialLayout,2u);
}
SG unsigned albedoTexel(int at) {
    return materialPage::read(reinterpret_cast<const unsigned*>(params.atlas),unsigned(at),
                              params.materialLayout,materialPage::Albedo);
}
SG unsigned texel(float u,float v) {
    if(!params.atlas || params.atlasWidth<=0) return 0xffffffffu;
    return albedoTexel(atlasIndex(u,v));
}
SG void quadUv(const Quad& q,unsigned tri,float b,float c,float& u,float& v) {
    const Vertex &a=q.v[0], &p=q.v[1+tri], &w=q.v[2+tri];
    u=a.u+b*(p.u-a.u)+c*(w.u-a.u);
    v=a.v+b*(p.v-a.v)+c*(w.v-a.v);
}
SG V quadTint(const Quad& q,unsigned tri,float b,float c) {
    return rgbaVertex(q.v[0].rgba)*(1.f-b-c)+rgbaVertex(q.v[1+tri].rgba)*b+rgbaVertex(q.v[2+tri].rgba)*c;
}
// See api/VertexNormals. Use the existing 100-byte quad, retaining UVs, a
// pigment, exact axis directions and the upper bits reserved against contacts.
SG V cornerDirection(unsigned code) {
    return vec(code&1023u,(code>>10)&1023u,(code>>20)&1023u)-gray(511.f);
}
SG V interpolatedNormal(const Vertex& a,const Vertex& b,const Vertex& c,float v,float w,V ng) {
    const V ns=unit(cornerDirection(a.rgba)*(1.f-v-w)+cornerDirection(b.rgba)*v+cornerDirection(c.rgba)*w);
    return dot3(ns,ng)>.001f?ns:ng;
}
SG unsigned textureAt(const Quad& q,unsigned tri,float b,float c) {
    float u,v; quadUv(q,tri,b,c,u,v);
    return texel(u,v);
}
SG bool maskedEmitter(unsigned m) { return kind(m)==5 && ((m>>16)&1u); }
#ifdef SPECTRALGI_REALTIME
// A vanilla sprig is roughly two texels wide. Fade to its coverage and colour as it
// falls below a render pixel. Shadow rays still see actual holes, not opaque mip levels.
SG float leafMinification(float distance) {
    const float footprint=distance*(2.f*params.camera[12]/params.height);
    return smooth01((footprint-.055f)*6.f);
}
SG float leafPatch(int at,V& sum) {
    const int stride=params.atlasWidth;
    const int x=(at%stride)&~1, y=(at/stride)&~1;
    float count=0.f;
    sum=gray(0.f);
    for(int j=0;j<2;++j) for(int i=0;i<2;++i) {
        const int index=min(y+j,params.atlasHeight-1)*stride+min(x+i,stride-1);
        const unsigned c=albedoTexel(index);
        if((c>>24)>=96) { sum=sum+rgbaVertex(c); count+=1.f; }
    }
    return count;
}
#endif
#ifdef SPECTRALGI_OPTIX
extern "C" __global__ void __anyhit__trace() {
    unsigned i=optixGetPrimitiveIndex();
    const Quad& q=params.sections[optixGetInstanceId()][i>>1];
    if(kind(q.material)==3 && params.dryVolumes.count) {
        if(optixGetRayVisibilityMask()==RAY_PROBE) return;
        const auto o=optixGetWorldRayOrigin(),d=optixGetWorldRayDirection();
        const float t=optixGetRayTmax();
        if(params.dryVolumes.excludes(o.x+t*d.x,o.y+t*d.y,o.z+t*d.z,optixGetRayVisibilityMask()))
            optixIgnoreIntersection();
        return;
    }
    if(kind(q.material)!=4 && !maskedEmitter(q.material)) return;
    if(kind(q.material)==4 && (q.material&FOLIAGE) && !params.foliageOff && !(optixGetRayVisibilityMask()&VIS_LOOK)) {
        const float3 o=optixGetObjectRayOrigin(), d=optixGetObjectRayDirection();
        if(!foliageTested(q,vec(o.x,o.y,o.z),vec(d.x,d.y,d.z),optixGetRayTmax(),__uint_as_float(optixGetPayload_0()))) { optixIgnoreIntersection(); return; }
    }
    float2 b=optixGetTriangleBarycentrics();
    float u,v; quadUv(q,i&1,b.x,b.y,u,v);
    const unsigned alpha=texel(u,v)>>24;
#ifdef SPECTRALGI_REALTIME
    if(canopy(q.material) && optixGetRayVisibilityMask()==(VIS_PRIMARY|VIS_LOOK) &&
       !(params.flags&REFERENCE) && !params.leafOff && params.atlas) {
        const float blend=leafMinification(optixGetRayTmax());
        // Keep the expected area of each 2x2 patch. Majority voting plugged the
        // holes in spruce; making this decision per frame caused sparkling.
        if(blend>.25f) {
            const int at=atlasIndex(u,v);
            const unsigned patch=(at/params.atlasWidth/2)*65536u+(at%params.atlasWidth/2);
            // The same sprite repeats across a crown. Anchor the choice to the
            // face, not the triangle, instance upload order or the camera.
            const Vertex& a=q.v[0];
            const unsigned h=hash32(patch^unsigned(int(a.x))*73856093u^unsigned(int(a.y))*19349663u^unsigned(int(a.z))*83492791u);
            if(blend>.25f+.90f*((h>>16)*(1.f/65536.f))) {
                V unused;
                const float count=leafPatch(at,unused);
                if(float(h&3u)>=count) optixIgnoreIntersection();
                return;
            }
        }
    }
#endif
    if(alpha<96) optixIgnoreIntersection();
}
#endif
// Emissive materials: bits 8..15 = radiance scale in quarter units, bit 16 = only the
// bright texels emit (torch flames, lantern glass) instead of the whole sprite.
#include "lamp_mask.h"
#include "torch_profile.h"
SG float emissionScale(unsigned m) { return encodedEmission(m); }
// Mode bit 0 retains cutout visibility. Bit 1 selects LabPBR alpha instead of a luminance mask.
SG float emissionMask(V srgb,unsigned mode,int at) {
    const unsigned a=(mode&lamp::Authored) && params.specAtlas ? specTexel(at)>>24 : 0u;
    return lamp::mask(maximum(srgb),mode,a);
}
SG bool stockTorch(unsigned mode,float scale) {
    return wick::candidate(mode,scale) && !graphics::active(params.shaders,graphics::Emission)
        && !graphics::active(params.shaders,graphics::Illuminant);
}
SG wick::Head torchHead(const Quad& q) {
    const int rows=params.atlasUvHeight>0?params.atlasUvHeight:params.atlasHeight;
    return wick::find(q,reinterpret_cast<const unsigned*>(params.atlas),params.atlasWidth,params.atlasHeight,rows,
                      params.materialLayout);
}
SG V torchColor(wick::Head h,unsigned label,float scale) {
    const int i=wick::index(h,params.atlasWidth,label);
    const V rgb=rgbaVertex(albedoTexel(i));
    return linear(rgb)*(scale*lamp::mask(maximum(rgb),lamp::Torch|lamp::Cutout,0u));
}
// Hit and connection evaluation must use the same atlas coordinates and
// spectrum. In particular, keep all non-head texels on the stock mask.
#if defined(SPECTRALGI_OPTIX)
static __device__ __noinline__
#else
SG
#endif
V torchRadiance(const Quad& q,float u,float v,float scale,V fallback) {
    const wick::Head h=torchHead(q);
    if(!h.kind) return fallback;
    const int rows=params.atlasUvHeight>0?params.atlasUvHeight:params.atlasHeight;
    const float x=u*params.atlasWidth-h.x,y=v*rows-h.y;
    if(x< -1.f || x>=1.f || y< -1.f || y>=1.f) return fallback;
    const auto s=wick::sample(h,x,y);
    return torchColor(h,s.label,scale*s.gain);
}
// LabPBR specular texel -> BSDF parameters. Default (no atlas): rough dielectric.
SG unsigned char decodeSpec(unsigned s,V albedo,V& diffuse,V& f0,float& alpha,float& translucency) {
    float rough=1.f-(s&255u)*(1.f/255.f);
    alpha=fmaxf(rough,.045f); alpha*=alpha;
    int g=(s>>8)&255, b=(s>>16)&255;
    // metals: 230..237 predefined (their N, K reflectance TINTED by the albedo, as LabPBR specifies: the albedo then
    // tints the reflections instead of shading diffusely), 238..255 albedo as F0
    if(g<230) {
        f0=gray(g*(1.f/255.f));
        // The diffuse albedo ceiling is for painted dielectric surfaces. A white metal tint must
        // leave the measured Fresnel response intact, including on very rough surfaces.
        diffuse=vec(fminf(albedo.x,ALBEDO_CAP),fminf(albedo.y,ALBEDO_CAP),fminf(albedo.z,ALBEDO_CAP));
        translucency=b>=65?.5f*(b-65)*(1.f/190.f):0.f;
        return 0;
    }
    diffuse=gray(0.f); translucency=0.f;
    if(g>=238 && g<=245 && (s>>16)==0xfffeu) {
        // Internal vanilla profiles carry their metal colour in the base texture already.
        // Keep its relative highlights, not a second layer of the same coloured filter.
        g-=8;
        albedo=gray(sqrtf(maximum(albedo)));
    }
    if(g>237) { f0=albedo; return 255; }
    f0=labMetal(g)*albedo;
    return static_cast<unsigned char>(g);
}
// Medium beyond a face shared by two adjacent transmissive blocks (see boundary()). The mod writes it
// into the four vertex alpha bytes: the kind, then the three colour bytes of a material word. Vanilla's
// alpha (255) is not a medium kind, so unmarked quads read as 0.
SG unsigned contactOf(const Quad& q) {
    unsigned k=q.v[0].rgba>>24;
    if(!(k==1u || k==2u || k==3u || k==6u)) return 0u;
    return k|((q.v[1].rgba>>24)<<8)|((q.v[2].rgba>>24)<<16)|((q.v[3].rgba>>24)<<24);
}
#include "wet.cuh"
#include "snow.cuh"
SG float glassAlpha(const Surface& s,float u,float t) {
    float value=0.f;
    if((unsigned(params.camera[C_FEATURES])&ROUGH_SOLIDS) && params.specAtlas)
        value=float(255u-(specTexel(atlasIndex(u,t))&255u))*(1.f/255.f);
    return graphics::frost(value,s.material,s.point,s.ng,u,t);
}
// Fixed branches are selected only by callers that checked the material
// word. Medium probes need the plane and contact without texture work.
// Light paths need transmission, coverage and the geometric plane.
// The opaque BSDF is evaluated later at the receiver.
enum class SurfaceRead { Full, Diffusion, Filter, Boundary, Transmission };
template<SurfaceRead Read=SurfaceRead::Full> SG Surface unpack(Hit h,V origin,V dir) {
    const Quad& q=params.sections[h.instance][h.primitive>>1];
    unsigned tri=h.primitive&1, m=q.material, k=Read==SurfaceRead::Filter?7u:
        Read==SurfaceRead::Diffusion?diffusion::MATERIAL:kind(m);
    const Vertex &a=q.v[0],&b=q.v[1+tri],&c=q.v[2+tri];
    float v=(h.uv&65535u)*(1.f/65535.f),w=(h.uv>>16)*(1.f/65535.f);
    V e1=position(b)-position(a), e2=position(c)-position(a);
    V n=unit(cross3(e1,e2));
    Surface s{};
    s.point=onSegment(origin,dir,h.t,n); s.ng=n; s.ns=n; s.material=m; s.instance=h.instance; s.quad=h.primitive>>1;
    s.albedo=gray(1.f); s.f0=gray(.04f); s.alpha=.25f;
    s.displaced=k==3 && h.instance+1u==params.waterMesh.instance;
    // Packed droplet normals occupy the vertex words used for
    // medium contacts on block faces. Never read them as a contact.
    if(k==LIQUID_DROP) {
        s.f0=gray(WATER_R0); s.alpha=0.f; s.upperTriangle=tri;
        return s;
    }
    if(k==3) s.upperTriangle=tri;
    if(dielectric(m)) s.contact=contactOf(q);
    if constexpr (Read==SurfaceRead::Boundary) return s;
    if(k==6) {
        float u,t;
        quadUv(q,tri,v,w,u,t);
        s.boundaryAlpha=glassAlpha(s,u,t);
        return s;
    }
    if(k==3) {
        if(!s.contact && sea::aerated(params.waves)) {
            float falls=0.f;
            if(params.waves.falls.offset) {
                const auto r=cascade::range(s.point,params.waves);
                if(r.last>r.first) falls=cascade::bubbles(s.point,n,params.waves,r);
            }
            const V face=slopeBase(n,s.displaced);
            const auto foam=sea::combine(falls,sea::whiteWater(s.point,face,params.waves));
            if(foam.area>0.f) {
                // All sources share one area mixture. The remaining
                // uncovered fraction keeps the underlying water boundary.
                s.coverage=foam.area;
                s.albedo=sea::foamColor()*foam.base;
                s.f0=gray(WATER_R0); s.alpha=.39f;
                s.ns=waterNormal(face,s.point,params.camera[C_TIME],params.waves);
                if(params.shaders.mask&graphics::WalkMask&graphics::SurfaceStages) {
                    float u,t;
                    quadUv(q,tri,v,w,u,t);
                    graphics::edit(s,u,t);
                }
            }
        }
        return s;
    }
    if constexpr (Read==SurfaceRead::Transmission) {
        // Drops, solid dielectric boundaries and water were handled
        // above. Keep the pane caps, frosted surfaces and thin filters.
        if(k!=1 && k!=2 && k!=7) return s;
    }
    if(k==SPRAY_MATERIAL) {
        // The parcel encloses many tiny scattering droplets. Its projected
        // streak is shaded as a smooth ellipsoid under the incident light.
        s.ns=unit(cascade::sprayGradient(a.rgba)*(1.f-v-w)+
                  cascade::sprayGradient(b.rgba)*v+cascade::sprayGradient(c.rgba)*w);
        s.albedo=vec(.69f,.76f,.78f); s.f0=gray(WATER_R0); s.alpha=.25f;
        if(params.shaders.mask&graphics::WalkMask&graphics::SurfaceStages)
            graphics::edit(s,v,w);
        return s;
    }
    if(k==5 && (m&UNIFORM_EMITTER)) {
        s.emission=graphics::emission(linear(rgbaVertex(a.rgba))*encodedEmission(m),.5f,.5f);
        s.albedo=s.f0=gray(0.f);
        return s;
    }
    if(k==8) {
        // Map tint from observed terrain. No atlas coordinates, no PBR map or
        // fabricated emissive surfaces. Distant water represents the whole column.
        const bool water=(m&256u)!=0u;
        s.albedo=linear(rgbaVertex(a.rgba));
        s.alpha=water?.046f:.72f;
        if(water && n.y>.5f) {
#ifdef SPECTRALGI_REALTIME
            if(params.waves.count && params.height>0 && !(params.flags&REFERENCE))
                s.ns=distantWaves(s.point,read3(params.camera),2.f*params.camera[12]/params.height,params.waves,s.alpha);
            else
#endif
                s.ns=waterNormal(n,s.point,params.camera[C_TIME],params.waves);
        }
        s.f0=gray(water?.0204f:.035f);
        if(params.shaders.mask&graphics::WalkMask&graphics::SurfaceStages) graphics::edit(s,0.f,0.f);
        return s;
    }
    float u,t;
    quadUv(q,tri,v,w,u,t);
    unsigned tex=texel(u,t);
    const bool corners=(m&0x00fffffbu)==0x006e6000u;
    V tint;
    if(corners) {
        tint=gray(1.f);
        s.ns=interpolatedNormal(a,b,c,v,w,n);
    } else tint=quadTint(q,tri,v,w);
    if (params.panels && h.instance>=params.panelBase) {
        const auto& model=params.panels[h.instance-params.panelBase];
        if (model.flat) tint=rgbaVertex(model.tint);
    }
    V srgb=rgbaVertex(tex)*tint;
#ifdef SPECTRALGI_REALTIME
    float leafLod=0.f;
    if(Read!=SurfaceRead::Transmission && canopy(m) && !params.leafOff && !(params.flags&REFERENCE) && params.atlas) {
        const V vEye=s.point-read3(params.camera);
        leafLod=leafMinification(sqrtf(dot3(vEye,vEye)));
        V sum;
        const float count=leafPatch(atlasIndex(u,t),sum);
        // Even close up, part of a thin leaf's colour comes from its neighbours.
        // Never include the colour stored in a transparent texel in this average.
        if(count>0.f) srgb=mix3(srgb,sum*tint*(1.f/count),(tex>>24)<96?1.f:.2f+.8f*leafLod);
    }
#endif
    V albedo=linear(srgb);
    float texAlpha=(tex>>24)*(1.f/255.f);
    if(k==7) {
        // Vanilla alpha blending of a constant-alpha sprite, read as a thin colour filter.
        s.albedo=mix3(gray(1.f),albedo,texAlpha);
        return s;
    }
    if(k==1 || k==2) {
        s.boundaryAlpha=glassAlpha(s,u,t);
        // Glass, glass panes and stained glass (panes' edge strips included) are bulk dielectrics:
        // vanilla's frame/streak texels are ignored (they read as an opaque white grid), stained
        // glass tints by absorption. Only tinted glass keeps its frame texels (alpha > .7) as film.
        if(m!=TINTED_GLASS) {
            if(!s.contact && s.boundaryAlpha==0.f) {
                // Passing s.ns by reference here forces the whole surface
                // into the OptiX continuation even on paths without glass.
                V cap;
                if(params.waves.rain>0.f && (unsigned(params.camera[C_FEATURES])&WET_SURFACES) &&
                   params.camera[C_WET]>0.f &&
                   rainGlass::relief(cap,s.point,s.ng,params.waves,params.camera[C_WET],
                                     params.camera[C_SPEED],params.camera[C_WIND])) {
                    s.ns=cap;
                    s.coat=255;
                }
                graphics::glassWater(s,u,t);
            }
            return s;
        }
        s.coverage=sat((texAlpha-.7f)*(1.f/.3f));
        if(s.coverage<=0.f) return s;
    }
    if constexpr (Read==SurfaceRead::Transmission) return s;
    const int at=atlasIndex(u,t);
    if(k==5) {
        const unsigned mode=lamp::mode(m);
        const float scale=emissionScale(m),mask=emissionMask(srgb,mode,at);
        const V base=albedo*(scale*mask);
        s.emission=mask>0.f && stockTorch(mode,scale)?torchRadiance(q,u,t,scale,base):graphics::emission(base,u,t);
    }
    unsigned spec=params.specAtlas?specTexel(at):0x00000a28u;
    // A moving model can share an atlas texel between different parts.
    // The cutout marker carries smoothness and the bare metal tag in
    // the upper half word. Reuse the generated LabPBR decode below.
    if((m&65535u)==0x5a04u && (m>>24)-238u<8u) spec=0xfffe0000u|(m>>16);
    s.metal=decodeSpec(spec,albedo,s.albedo,s.f0,s.alpha,s.layer.share);
    // The middle bytes of an ordinary opaque or cutout quad may carry
    // a pile marker and its area coverage. Leave every LabPBR channel intact.
    if((k==0 || k==4) && (m&0xff00u)==0x5400u && !s.metal && s.layer.share==0.f)
        s.layer.share=-float((m>>16)&255u)*(1.f/255.f);
#ifndef SPECTRALGI_RGB_WALK
    // Ordinary solids, cutouts and built-in diffusion profiles reserve
    // 0x41..0x5f in the high byte. Maps and custom diffusion own that byte.
    if(!s.metal && (m>>29)==2u &&
       (k==0 || k==4 || (k==diffusion::MATERIAL && ((m>>8)&255u)<diffusion::Authored)))
        s.pigment=(m>>24)&31u;
#endif
    if(params.normalAtlas) {
        unsigned nt=normalTexel(at);
        float x=(nt&255u)*(2.f/255.f)-1.f, y=((nt>>8)&255u)*(2.f/255.f)-1.f;
        s.albedo=s.albedo*(((nt>>16)&255u)*(1.f/255.f));   // material AO
        if(fabsf(x)+fabsf(y)>.02f) {
            // Tangent frame from the quad UVs; LabPBR normals are DirectX (+y = +v, image down).
            float du1=b.u-a.u,dv1=b.v-a.v,du2=c.u-a.u,dv2=c.v-a.v, det=du1*dv2-du2*dv1;
            if(fabsf(det)>1e-12f) {
                V T=(e1*dv2-e2*dv1)*(1.f/det), B=(e2*du1-e1*du2)*(1.f/det);
                T=unit(T-s.ns*dot3(s.ns,T));
                V Bo=cross3(s.ns,T);
                if(dot3(Bo,B)<0.f) Bo=-Bo;
                const V mapped=unit(T*x+Bo*y+s.ns*sqrtf(sat(1.f-x*x-y*y)));
                if(!corners || dot3(mapped,n)>.001f) s.ns=mapped;
            }
        }
    }
    if(canopy(m) && !params.leafOff) {
        // Leaf orientation. A fancy leaf block stands for a volume of leaves, but it is drawn as six sheets whose texels
        // all faced the cube's sides: a vertical side got no sun at noon (neither reflected nor through its translucency
        // lobe, both around the face normal), the inside of a block - seen through every hole - only light that came in
        // through another sheet, so canopies were near black wherever the sun did not hit a face head-on. Every texel
        // now stands for one leaf with its own orientation, fixed per block, face and texel (no temporal noise): the
        // leaves of a spherical leaf angle distribution as seen through the face, i.e. weighted by their projected area
        // along the face normal (cosine-distributed around it; uniform orientations gave too many edge-on, near-black
        // texels: speckle). Light reflects off the side of the leaf it reaches and is transmitted to the other side
        // (Bsdf::leaf), so shaded faces show the sun through leaves and leaves catching it.
        const V local=position(a)+e1*v+e2*w;
        const int bx=int(floorf(local.x-n.x*.5f)), by=int(floorf(local.y-n.y*.5f)), bz=int(floorf(local.z-n.z*.5f));
        const unsigned face=fabsf(n.x)>.5f?(n.x>0.f?0u:1u):fabsf(n.y)>.5f?(n.y>0.f?2u:3u):(n.z>0.f?4u:5u);
        // one leaf per 2x2 texels (vanilla's leaf shapes are ~2 texels: per-texel orientations read as pixel noise)
        const int at0=atlasIndex(u,t), tx=(at0%params.atlasWidth)>>1, ty=(at0/params.atlasWidth)>>1;
        unsigned h=hash32((unsigned(ty)*65536u+unsigned(tx))*6u+face);
        h=hash32(h^unsigned(bx)*73856093u^unsigned(by)*19349663u^unsigned(bz)*83492791u);
        // cos^3 lobe around the face normal (c = u^(1/4), mean .8): the cosine lobe of a full spherical distribution
        // (mean .67) made close canopies a patchwork of sunlit and sky-lit (grey) squares; with the tilted sun path the
        // faces' own orientation already lights every side by reflection or transmission.
        const float c=sqrtf(sqrtf((h&65535u)*(1.f/65536.f)+.5f/65536.f)), phi=(h>>16)*(2.f*PI/65536.f);
        const float r=sqrtf(fmaxf(0.f,1.f-c*c));
        const Frame f=frameOf(n);
        s.ns=unit(toWorld(f,vec(r*cosf(phi),r*sinf(phi),c)));
#ifdef SPECTRALGI_REALTIME
        if(!(params.flags&REFERENCE)) {
            // One spray spans several blocks. Use the section translation, not a rounded
            // hit point: both triangles and both sides of a block must agree. The floating
            // origin moves in multiples of 1024 blocks.
            const V offset=local-vec(bx+.5f,by+.5f,bz+.5f);
            const unsigned x=unsigned(int(roundf(s.point.x-local.x))+bx)&1023u;
            const unsigned z=unsigned(int(roundf(s.point.z-local.z))+bz)&1023u;
            const unsigned y=unsigned(int(roundf(s.point.y-local.y))+by);
            const unsigned branch=hash32((x>>1)*73856093u^y*19349663u^(z>>1)*83492791u);
            const V lean=vec(float(branch&255u),float((branch>>8)&255u),float((branch>>16)&255u))*(.90f/255.f)-gray(.45f);
            const V fan=unit(n*.58f+offset*.50f+lean+vec(0.f,.32f*(1.f-fabsf(n.y)),0.f));
            s.ns=unit(mix3(fan,s.ns,.45f-.19f*leafLod));
            // Broaden the generated wax highlight. Do not override a pack's metal or varnish.
            if(((spec>>8)&65535u)==0xff0au && (spec&255u)<96u) {
                s.alpha=fmaxf(s.alpha,.76f);
                s.f0=s.f0*.72f;
                // Biome colours were authored for a white diffuse sky. Temper highly
                // saturated green reflectance before subsequent bounces amplify the tint.
                const float green=sat(3.f*(s.albedo.y-fmaxf(s.albedo.x,s.albedo.z)));
                s.albedo=mix3(s.albedo,gray(luminance(s.albedo)),.18f*green);
            }
        }
#endif
    }
    // A pack's bent panels and tangent-space maps have already supplied the shading normal.
    // Keep the same two-sided scattering and transmission energy as the procedural canopy.
    if(k==4 && (m&FOLIAGE) && !params.leafOff) {
        s.leaf=true;
        // The leaf texture is what a leaf REFLECTS (vanilla shows it as the lit leaf); a real leaf transmits about as much
        // as it reflects (green: R ~ T ~ .1-.15). Reading the texture as reflection + transmission together halved the
        // reflected part: canopies read dark and grey next to vanilla's. Total = reflectance / (1 - translucency).
        // A paired reference further colours the transmitted side in the BSDF (leaf.cuh).
        if(s.layer.transmission()>0.f && s.layer.transmission()<1.f) {
            const float k=1.f/(1.f-s.layer.transmission());
            s.albedo=vec(fminf(s.albedo.x*k,ALBEDO_CAP),fminf(s.albedo.y*k,ALBEDO_CAP),fminf(s.albedo.z*k,ALBEDO_CAP));
        }
    }
    const unsigned marker=(m>>8)&255u;
    const float strength=marker==wood::U || marker==wood::VAxis?float((m>>16)&255u)*(1.f/255.f):0.f;
    V grain=marker==wood::VAxis?vec(strength,0,1):vec(strength,1,0);
    if(params.shaders.mask&graphics::WalkMask&graphics::SurfaceStages) grain=graphics::edit(s,u,t,grain);
    if(grain.x>0.f && (k==0 || k==4) && !s.metal && !s.leaf && s.layer.share==0.f &&
       (unsigned(params.camera[C_FEATURES])&ROUGH_DIFFUSE))
        s.layer=wood::map(grain,e1,e2,b.u-a.u,b.v-a.v,c.u-a.u,c.v-a.v);
    if(int(params.camera[C_FEATURES])&WET_SURFACES) {
        // Carry LabPBR porosity to the incident side test. A sea or a
        // covered swimming pool can saturate a bed even during a drought.
        // The 65..255 range is reserved for subsurface transmission.
        const unsigned pore=(spec>>16)&255u;
        if((k==0 || k==4) && !s.metal && !s.leaf && pore<=64u)
            s.pores=static_cast<unsigned char>(pore);
        if(params.camera[C_WET]>.0001f) wet::apply(s,spec,u,t);
    }
    if(params.camera[C_SNOW]>0.f && (k==0 || k==4)) snowFilm::apply(s,u,t);
    return s;
}
SG V interfaceOrigin(const Surface& s,V out) {
    if(s.material==LIQUID_DROP && dot3(s.ng,out)<0.f)
        return cascade::insideDrop(params.sections[s.instance][s.quad],s.upperTriangle,s.point,s.ng,out);
    return offsetPoint(s.point,s.ng,out);
}
SG unsigned materialOf(Hit h) { return params.sections[h.instance][h.primitive>>1].material; }
// A ray can start in a solid without a medium record (an imported
// camera, arbitrary probe, or the first hit after an omitted mesh face).
// Recover it BEFORE free flight so Beer, scattering and reflection agree
// with the incident index used by Snell's law. Preserve a known stack:
// open water faces and nested dielectrics cannot be classified by winding.
SG void recoverIncident(Media& m,const Surface& s,bool front) {
    if(!m.current && dielectric(s.material))
        m.current=boundary(m,s.material,front,s.contact).from;
}
SG void recoverIncident(Media& m,Hit h,V o,V d) {
    if(!m.current && h.t>=0.f && dielectric(materialOf(h))) {
        const auto s=unpack<SurfaceRead::Boundary>(h,o,d);
        recoverIncident(m,s,dot3(d,s.ng)<0.f);
    }
}
SG V cameraOrigin() { return read3(params.camera); }
SG V sun() { return unit(read3(params.camera+C_SUN)); }
SG float skyDaylight() { return sat(params.camera[C_DAYLIGHT]); }

// ---------------------------------------------------------------- Sky and key light
// Clear-sky direct sunlight: Kasten-Young air mass m and the optical depth per air mass at the R/G/B primaries
// (Rayleigh .0088 lambda^-4.05 + aerosol, Angstrom beta .04 alpha 1.3, + ozone in green: .12 / .19 / .33),
// relative to the sun at the zenith (white there). The sun is near white at noon, orange at 10 degrees (m 5.6:
// .58 .42 .21) and deep red at the horizon, and far dimmer at low elevations than at noon.
SG V sunTransmittance(float y) {
    float c=sat(y), zenith=acosf(c)*(180.f/PI);
    float m=1.f/(c+.50572f*powf(fmaxf(96.07995f-zenith,.1f),-1.6364f));
    float k=fmaxf(m-1.f,0.f);
    return vec(expf(-.12f*k),expf(-.19f*k),expf(-.33f*k));
}
// Perpendicular irradiance of the zenith sun. With the sky below this gives the clear-sky energy balance: on a
// horizontal surface direct sun is ~5-6x the sky's diffuse light at high sun (measured clear skies: diffuse is
// 10-15% of the total), so sunlit surfaces dominate and shade is clearly darker, as in daylight photographs.
constexpr float SUN_ZENITH_G=12.6f;
SG bool customSky() { return params.hdri || params.sky.map; }
SG V domeKey() { return color3(params.sky.map[params.sky.width*params.sky.height]); }
SG V sunIrradiance() { if (params.sky.map) return sun().y>0.f?domeKey():gray(0.f); return vec(13.5f,SUN_ZENITH_G,11.4f)*sunTransmittance(sun().y)*skyDaylight(); }
// Sky brightness with the sun's elevation (on top of skyDaylight()): the clear sky keeps brightening until the sun is
// ~30 degrees up instead of reaching full brightness at 11 degrees, so dawn and dusk are dim and noon is bright.
SG float skyLevel(float sunY) { const float t=sat(sunY*2.f); return .3f+.7f*t*t*(3.f-2.f*t); }
// Moonlight at a game level (a physical full moon, .25 lx, would be ~700x darker: nothing could be seen).
SG V moonIrradiance() { if (params.sky.map) return sun().y<=0.f?domeKey():gray(0.f); return vec(.70f,.82f,1.10f)*(.022f*params.camera[C_MOON]); }
// The sun (or the moon at night) is a small cone light: E = perpendicular irradiance,
// mean radiance E/solid over the cone. `bend` carries the sampled direction in air
// when the receiver is inside a refracting medium (zero otherwise).
struct KeyLight { V dir,E,bend; float cosMax,solid; bool sun; float oneMinusCos; };
SG KeyLight keyLight() {
    V s=sun();
    if(s.y>0.f) return {s,sunIrradiance(),gray(0.f),SUN_COS,2.f*PI*SUN_1MC,true,SUN_1MC};
    const float om=lunar::aperture(params.camera[C_MOON_OM]);
    return {-s,moonIrradiance(),gray(0.f),1.f-om,2.f*PI*om,false,om};
}
SG V nightSky(V d) {
    float up=sat(d.y), rain=sat(params.camera[C_RAIN]);
    V base=vec(.0030f,.0042f,.0080f)*((.35f+.65f*sqrtf(up))*(1.f-.6f*rain));
    float mu=sat(dot3(d,-sun()));
    V halo=vec(.60f,.70f,.90f)*(params.camera[C_MOON]*(.004f*powf(mu,12.f)+.02f*powf(mu,180.f)));
    return (base+halo)*(1.f-skyDaylight());
}
SG V daySky(V d) {
    float day=skyDaylight(), altitude=sat(d.y);
    V world=read3(params.camera+C_SKY);
    if(maximum(world)<.0001f) world=vec(.34f,.54f,.92f);
    V s=sun(), T=sunTransmittance(fmaxf(s.y,0.f));
    // Sunset glow: the horizon toward the sun takes the sun's transmitted colour.
    float flat=sat(.5f+.5f*(d.x*s.x+d.z*s.z)*rsqrtf(fmaxf(1e-6f,(d.x*d.x+d.z*d.z)*(s.x*s.x+s.z*s.z))));
    float glow=(1.f-sat(s.y*3.f))*flat*flat*powf(1.f-altitude,3.f);
    V horizon=mix3(vec(.66f,.76f,.92f),T*(1.f/fmaxf(T.x,1e-3f))*.95f,glow);
    V base=mix3(horizon,world*.90f+gray(.10f),sqrtf(altitude));
    if(d.y<0.f) base=base*mix3(gray(1.f),gray(.35f),sat(-d.y*4.f)).x;
    V radiance=base*(.030f+.94f*day*skyLevel(s.y));
    float mu=sat(dot3(d,s));
    if(d.y>-.015f && day>0.f)
        radiance=radiance+vec(1.f,.83f,.62f)*T*((.12f*powf(mu,52.f)+.025f*powf(mu,6.f))*day);
    float rain=sat(params.camera[C_RAIN]);
    return mix3(radiance,gray(luminance(radiance)),.7f*rain);
}
// Diffuse sky only; the key light cone is added separately (keyRadiance).
SG V skyRadiance(V d,float pixel=0.f,bool display=false) {
    if(params.sky.map) {
        const auto& sky=params.sky;
        V base=cloudDrops::background(sky,d);
        if(stellar::visible(sky,d)) base=base+stellar::display(sky,d,pixel);
#if defined(SPECTRALGI_REALTIME) || !defined(SG_FIXED_WALK)
        if(sky.glow && d.y>0.f) {
            const V w=airglow::weights(sky,skyUV(sky,d));
            return display && sky.displayGlow?airglow::display(sky,w,base):base+airglow::proxy(sky,w);
        }
#endif
        return base;
    }
    V radiance=nightSky(d);
    if(params.hdri) return radiance+latLongLookup(d,params.hdri,params.hdriWidth,params.hdriHeight,params.camera[C_HDRI_TURN])*(params.camera[C_HDRI_GAIN]*(.030f+.94f*skyDaylight()));
    return radiance+daySky(d);
}
// Inside the cone: |d - axis|^2 = 2 (1 - cos) <= 2 oneMinusCos (the chord is computed to ~1e-5 relative; dot >= cosMax
// is not: one float ulp of cos is 0.5% of the cone's width).
SG bool inKeyCone(const KeyLight& k,V d) { const V c=d-k.dir; return dot3(c,c)<=2.f*k.oneMinusCos; }
SG float cloudT(V p,V d) {
    return params.sky.shadow.samples?cloud::transmission(params.sky.shadow,p,d):1.f;
}
// The uniform cone density is unchanged. Multiply the incident radiance
// by the same unit-mean profile in all camera and light strategies.
SG float keyProfile(V d) {
    const auto& disc=params.sky.moon;
    return disc.values?lunar::profile(disc,d):1.f;
}
SG V keyRadianceSampled(const KeyLight& k,V d,V origin) {
    if(k.sun && d.y<-.015f) return gray(0.f);
    return k.E*(keyProfile(d)*cloudT(origin,d)/k.solid);
}
SG V keyRadiance(const KeyLight& k,V d,V origin) {
    return inKeyCone(k,d)?keyRadianceSampled(k,d,origin):gray(0.f);
}
// Uniform direction in the cone of half-angle given by oneMinusCos = 1 - cos (built from 1 - cos, not from cos).
SG V sampleConeOm(V axis,float oneMinusCos,unsigned& seed) {
    const float om=random01(seed)*oneMinusCos, c=1.f-om, s=sqrtf(fmaxf(0.f,om*(2.f-om)));
    float phi=2.f*PI*random01(seed), sp,cp;
    sincosf(phi,&sp,&cp);
    Frame f=frameOf(axis);
    return unit(toWorld(f,vec(s*cp,s*sp,c)));
}
SG V sampleKeyCone(const KeyLight& k,unsigned& seed) { return sampleConeOm(k.dir,k.oneMinusCos,seed); }
SG V sampleCone(V axis,float cosMax,unsigned& seed) { return sampleConeOm(axis,1.f-cosMax,seed); }

// -------------------------------------------------- Importance-sampled environment
#include "environment.cuh"

// ------------------------------------------------------------------- Area lights
SG V emitterCenter(const Emitter& e) { return color3(e.corner)+(color3(e.edgeU)+color3(e.diag)+color3(e.edgeV))*.25f; }
// Keep triangle coordinates through candidate selection. Atlas coordinates
// alone are not invertible for e.g. a single texel with a colour gradient.
struct EmitterCoord { float a,b; unsigned triangle; };
SG EmitterCoord emitterPoint(const Emitter& e,float r0,float r1,float r2,V& point,V& normal) {
    const bool first=r0<e.diag.w;
    const V ea=first?color3(e.edgeU):color3(e.diag), eb=first?color3(e.diag):color3(e.edgeV);
    const float s=sqrtf(r1), a=s*(1.f-r2), b=s*r2;
    point=color3(e.corner)+ea*a+eb*b;
    normal=unit(cross3(ea,eb));
    return {a,b,first?0u:1u};
}
SG V emitterRadiance(const Emitter& e,EmitterCoord p) {
    if(e.info.y==4.f)
        return graphics::emission(linear(rgbaVertex(__float_as_uint(e.info.z)))*e.info.x,.5f,.5f);
    const bool first=p.triangle==0u;
    const float u=e.edgeU.w+(first?e.uv.x:e.uv2.x)*p.a+(first?e.uv2.x:e.uv.z)*p.b;
    const float v=e.edgeV.w+(first?e.uv.y:e.uv2.y)*p.a+(first?e.uv2.y:e.uv.w)*p.b;
    unsigned t=texel(u,v);
    // Only texel-masked lamps have holes (the any-hit program removes the same texels from hits);
    // every texel of an unmasked lamp emits when a path hits it, so it must emit here as well.
    const unsigned mode=unsigned(e.info.y);
    if((mode&1u) && (t>>24)<96) return gray(0.f);
    V tint=rgbaVertex(__float_as_uint(e.info.z));
    if(e.ident.w!=0.f) {
        // Cropping is restricted to flat tints. These coordinates are
        // always those of the two original, untrimmed triangles.
        const Quad& q=params.sections[__float_as_uint(e.ident.x)][__float_as_uint(e.ident.y)];
        tint=quadTint(q,p.triangle,p.a,p.b);
    }
    V srgb=rgbaVertex(t)*tint;
    const float mask=emissionMask(srgb,mode,atlasIndex(u,v));
    const V base=linear(srgb)*(e.info.x*mask);
    if(mask>0.f && stockTorch(mode,e.info.x))
        return torchRadiance(params.sections[__float_as_uint(e.ident.x)][__float_as_uint(e.ident.y)],u,v,e.info.x,base);
    return graphics::emission(base,u,v);
}
SG int lightFloorDiv(int a,int b) { return a>=0?a/b:-((-a+b-1)/b); }
// Origin (in its own cell units) of light-grid level 1: the coarse cell holding level 0's centre, minus half the grid.
SG int lightCoarseOrigin(int a) { return lightFloorDiv(params.lightOrigin[a]+LIGHT_GRID/2,LIGHT_COARSE)-LIGHT_GRID/2; }
SG int lightCellOf(V p) {
    if(!params.lightCells) return -1;
    int x=__float2int_rd(p.x*(1.f/LIGHT_CELL))-params.lightOrigin[0];
    int y=__float2int_rd(p.y*(1.f/LIGHT_CELL))-params.lightOrigin[1];
    int z=__float2int_rd(p.z*(1.f/LIGHT_CELL))-params.lightOrigin[2];
    if(unsigned(x)<LIGHT_GRID && unsigned(y)<LIGHT_GRID && unsigned(z)<LIGHT_GRID) return (z*LIGHT_GRID+y)*LIGHT_GRID+x;
    // level 1 (coarse cells) beyond level 0
    const float s=1.f/(LIGHT_CELL*LIGHT_COARSE);
    x=__float2int_rd(p.x*s)-lightCoarseOrigin(0);
    y=__float2int_rd(p.y*s)-lightCoarseOrigin(1);
    z=__float2int_rd(p.z*s)-lightCoarseOrigin(2);
    if(unsigned(x)>=LIGHT_GRID || unsigned(y)>=LIGHT_GRID || unsigned(z)>=LIGHT_GRID) return -1;
    return LIGHT_GRID*LIGHT_GRID*LIGHT_GRID+(z*LIGHT_GRID+y)*LIGHT_GRID+x;
}
#include "light_distribution.cuh"
#ifdef SG_PREPARE
#include "light_probes.cuh"
#endif
#ifdef SPECTRALGI_REALTIME
// Dense scenes use a complete cut. For small sets and diagnostic runs
// keep the direct face table with planar backface rejection.
extern "C" __global__ void __raygen__lightGrid() {
    uint3 id=optixGetLaunchIndex();   // launched as LIGHT_GRID x LIGHT_GRID^2 LIGHT_LEVELS
    const int level=id.y/(LIGHT_GRID*LIGHT_GRID), yz=id.y%(LIGHT_GRID*LIGHT_GRID);
    int x=id.x, y=yz%LIGHT_GRID, z=yz/LIGHT_GRID;
    int cell=level*LIGHT_GRID*LIGHT_GRID*LIGHT_GRID+(z*LIGHT_GRID+y)*LIGHT_GRID+x;
    const float size=level?LIGHT_CELL*LIGHT_COARSE:LIGHT_CELL;
    V c=level?vec(lightCoarseOrigin(0)+x+.5f,lightCoarseOrigin(1)+y+.5f,lightCoarseOrigin(2)+z+.5f)*size
             :vec(params.lightOrigin[0]+x+.5f,params.lightOrigin[1]+y+.5f,params.lightOrigin[2]+z+.5f)*size;
    // distance floor: level 0 as before (d^2 >= 4); coarse cells half a cell (a lamp inside one does not take every slot)
    const float floor2=level?.25f*size*size:LIGHT_CELL;
    LightSlot* out=const_cast<LightSlot*>(params.lightCells)+cell*LIGHT_SLOTS;
#ifdef SG_PREPARE
    if(params.lightPower) {
        const_cast<LightPower*>(params.lightPower)[cell]=localLight::probe(c,size,cell,out);
        return;
    }
#endif
    if(params.groupedLights) {
        const float local=LightCut::build(params.lightNodes,c,floor2,out);
        if(params.lightPower) const_cast<LightPower*>(params.lightPower)[cell]={0.f,0.f,0.f,local};
        return;
    }
    float local=0.f;
    float weight[LIGHT_SLOTS]; unsigned index[LIGHT_SLOTS];
    int count=0;
    for(int i=0;i<params.emitterCount;++i) {
        const Emitter& e=params.emitters[i];
        V n=cross3(color3(e.edgeU),color3(e.edgeV)), d=c-emitterCenter(e);
        if(dot3(n,d)<-.5f*sqrtf(3.f)*size*sqrtf(dot3(n,n))) continue;
        float w=e.info.w/fmaxf(dot3(d,d),floor2);
        if(!(w>0.f)) continue;
        if(params.lightPower) local+=LightCut::potential(e.info.w,dot3(d,d),floor2);
        if(count<LIGHT_SLOTS) { weight[count]=w; index[count++]=i; continue; }
        int low=0;
        for(int k=1;k<LIGHT_SLOTS;++k) if(weight[k]<weight[low]) low=k;
        if(w>weight[low]) { weight[low]=w; index[low]=i; }
    }
    float total=0.f;
    if(params.lightPower) const_cast<LightPower*>(params.lightPower)[cell]={0.f,0.f,0.f,local};
    for(int k=0;k<count;++k) total+=weight[k];
    float sum=0.f;
    for(int k=0;k<LIGHT_SLOTS;++k) {
        if(k<count) {
            sum+=weight[k];
            const float edge=slotEnd(sum/total,k?out[k-1].cdf:0.f,count-1-k);
            out[k]={index[k],edge};
        } else out[k]={0xffffffffu,2.f};
    }
}
#endif

SG V rayDirection(const float* cam,float px,float py) { return rayDirectionSized(cam,px,py,params.width,params.height); }


// ---- helpers shared by the real-time walk and the offline integrators
SG Interface filmInterface(V dir,V ng) { return solveInterface(dir,dot3(dir,ng)<0.f?ng:-ng,1.f,FILM_IOR); }

// ------------------------------------------------------------------ Shadow rays
SG V hazeSigma() { return vec(.60f,.80f,1.f)*params.camera[C_HAZE]; }

SG bool naturalWater() { return (unsigned(params.camera[C_FEATURES])&NATURAL_WATER)!=0; }

SG V rgbExtinction(unsigned m) {
    if(naturalWater() && (kind(m)==3 || kind(m)==LIQUID_DROP)) {
        V unused;
        return aquatic::rgbExtinction(m,unused);
    }
    return extinction(m);
}
SG V segmentBeer(unsigned m,float d) {
    if(!dielectric(m)) return gray(1.f);
    const V a=rgbExtinction(m)*(-d);
    return vec(expf(a.x),expf(a.y),expf(a.z));
}

// Extinction along a segment of the medium it travels in, including optional air haze.
SG V mediumTransmittance(unsigned m,float d) {
    V a=m?rgbExtinction(m):(params.flags&SUN_ONLY)?gray(0.f):hazeSigma();
    return vec(expf(-a.x*d),expf(-a.y*d),expf(-a.z*d));
}

// Unclosed media at the streaming boundary. A missing ocean floor is
// optically deep, including after a scatter or refraction. Use identical
// tails for eye walks, phase-sampled escape and environment shadow rays.
// Retain the short fallback for solids such as a clipped glass building.
SG float openDepth(unsigned m) { return m && kind(m)!=3?16.f:96.f; }

SG float currentExposure() {
    if(params.camera[C_MANUAL]>0.f) return params.camera[C_MANUAL];
    float e=params.exposure?params.exposure[0]:0.f;
    return e>0.f?e:.83f;
}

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
    if(kind(m)==3) {
        if(naturalWater()) {
            sigmaT=aquatic::rgbExtinction(m,sigmaS);
            g=aquatic::profile(m,aquatic::LiveLoading).particles;
        } else { sigmaS=waterScattering(); sigmaT=extinction(m); g=.6f; }
        return true;
    }
    if(!m && params.camera[C_HAZE]>0.f) { sigmaS=hazeSigma(); sigmaT=sigmaS; g=.7f; return true; }
    return false;
}

SG float henyeyGreenstein(float mu,float g) {
    float d=fmaxf(1.f+g*g-2.f*g*mu,1e-6f);
    return (1.f-g*g)/(4.f*PI*d*sqrtf(d));
}

SG V sampleHenyeyGreenstein(V dir,float g,unsigned& seed) {
    float s=2.f*random01(seed)-1.f;
    float c=s;                                    // isotropic for g ~ 0 (the inversion below divides by g)
    if(fabsf(g)>1e-3f) { const float t=(1.f-g*g)/(1.f+g*s); c=clampf((1.f+g*g-t*t)/(2.f*g),-1.f,1.f); }
    float r=sqrtf(fmaxf(0.f,1.f-c*c));
    float phi=2.f*PI*random01(seed),sp,cp;
    sincosf(phi,&sp,&cp);
    Frame f=frameOf(dir);
    return toWorld(f,vec(r*cp,r*sp,c));
}

// A scattering vertex: surface BSDF or medium phase function.
struct Scatter {
    Bsdf bsdf;
    V wo;
    union { float g; float particles; unsigned diffusionFace; }; // HG, water or incident surface chart
    bool medium;
    unsigned char diffusionMask=0;
    bool aquatic=false;
    bool bubbles=false;
    int cell=-1; // path-guide slot (offline, guide.cuh)
};
static_assert(sizeof(Bsdf)==64 && sizeof(Scatter)==88,"Check stored photon layout");

// Keep proposals independent of active wavelengths, even for a light
// subpath that has selected a single lane. Clear water uses the green
// phase and bubbles use an envelope over the whole wavelength range.
SG float phasePdf(const Scatter& v,V in,V out) {
    if(v.bubbles) return bubble::phase(in,out).pdf();
    if(!v.aquatic) return henyeyGreenstein(dot3(in,out),v.g);
    return aquatic::lobes(in,out).value(aquatic::fraction(v.particles,aquatic::Green));
}
SG V samplePhase(const Scatter& v,unsigned& seed) {
    if(v.bubbles) return bubble::sample(-v.wo,seed);
    if(!v.aquatic) return sampleHenyeyGreenstein(-v.wo,v.g,seed);
    return aquatic::sample(-v.wo,aquatic::fraction(v.particles,aquatic::Green),seed);
}
SG BsdfEval evalScatter(const Scatter& v,V wi) {
    if(v.medium) {
        if(v.bubbles) {
            const auto ph=bubble::phase(-v.wo,wi);
            return {vec(ph.value(aquatic::Red),ph.value(aquatic::Green),ph.value(aquatic::Blue)),ph.pdf(),gray(0.f)};
        }
        if(!v.aquatic) {
            const float p=henyeyGreenstein(-dot3(v.wo,wi),v.g);
            return {gray(p),p,gray(0.f)};
        }
        const auto pair=aquatic::lobes(-v.wo,wi);
        const V rgb=vec(pair.value(aquatic::fraction(v.particles,aquatic::Red)),
                        pair.value(aquatic::fraction(v.particles,aquatic::Green)),
                        pair.value(aquatic::fraction(v.particles,aquatic::Blue)));
        return {rgb,rgb.y,gray(0.f)};
    }
    return evalBsdf(v.bsdf,v.wo,wi);
}

SG V waterNormalAt(V n,V p,float time) { return waterNormal(n,p,time,params.waves); }
SG bool roughDiffuse(const Bsdf& m) {
    return (unsigned(params.camera[C_FEATURES])&ROUGH_DIFFUSE) &&
           !m.leaf && !m.lambertOnly && !metalId(m) && m.layer.transmission()==0.f;
}
SG unsigned char diffuseResponse(const Surface& s) {
    if(kind(s.material)==3 && s.coverage>0.f) return WHITE_WATER;
    return foliage::response(s.leaf?foliage::profile(s.material):0u,s.pigment);
}
SG Bsdf makeBsdf(const Surface& s,V wo,unsigned incident) {
    Bsdf m{};
    // A procedural light has a black substrate with no interface. Treating
    // its zero F0 as an air pocket gave it total internal reflection in water.
    m.lambertOnly=kind(s.material)==5 && (s.material&UNIFORM_EMITTER);
    m.exterior=!m.lambertOnly && dielectric(incident)?kind(incident):0u;
    float side=dot3(wo,s.ng)>=0.f?1.f:-1.f;
    m.ng=s.ng*side; m.ns=s.ns*side; m.leaf=s.leaf; m.tag=s.tag; m.coat=m.exterior?0:s.coat;
    m.response=m.lambertOnly?BLACK_EMITTER:s.metal?s.metal:diffuseResponse(s);
    // A shading normal facing away from the viewer would leak light: fall back to ng. A leaf is two-sided: its
    // normal is turned towards the viewer instead (Bsdf::leaf).
    if(m.leaf) { if(dot3(m.ns,wo)<0.f) m.ns=-m.ns; }
    else if(dot3(m.ns,wo)<=1e-4f) m.ns=m.ng;
    m.diffuse=s.albedo; m.f0=s.f0; m.alpha=s.alpha;
    if(m.exterior==3u && s.pores) m.diffuse=immersion::saturated(m.diffuse,s.pores);
    // Wet fibres collapse into the dyed backing when immersed.
    if(kind(s.material)!=diffusion::MATERIAL && !(m.exterior && s.layer.sheen()>0.f))
        m.layer=s.layer;
    m.granular=roughDiffuse(m);
    m.pSpec=specularProbability(m,dot3(m.ns,wo),wo);
    return m;
}
// The surface with its original shading normal (no fallback), for transport evaluated from both ends: the
// fallback above depends on the direction a path arrived from, so a stored ns = ng would make the camera and the
// light end evaluate different BSDFs at the same vertex. The bidirectional core re-applies the fallback per
// evaluation from the camera-side direction (bidir::orient), which makes it one function of the direction pair.
SG Bsdf makeBsdfRaw(const Surface& s,V wo,unsigned incident) {
    Bsdf m=makeBsdf(s,wo,incident);
    m.ns=s.ns*(dot3(wo,s.ng)>=0.f?1.f:-1.f);
    return m;
}

#include "diffusion_material.cuh"

// Karis' analytic fit of the split-sum specular albedo (DLSS guide input, NRC factorization).
SG V specularAlbedo(V f0,float roughness,float nv) {
    float r0=1.f-roughness, r1=.0425f-.0275f*roughness, r2=1.04f-.572f*roughness, r3=.022f*roughness-.04f;
    float a004=fminf(r0*r0,exp2f(-9.28f*nv))*r0+r1;
    return f0*(r2-1.04f*a004)+gray(fmaxf(0.f,1.04f*a004+r3));
}
