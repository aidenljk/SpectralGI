#pragma once
// Scene access shared by the GPU programs (pathtrace.cu) and the CPU workers of the offline renderer:
// `params` is the OptiX launch parameter block on the GPU and a host Params with host pointers on the CPU.
// OptiX-only programs (trace, hit programs, table builders) are compiled with SPECTRALGI_OPTIX.
#include "bsdf.cuh"
// SUN_ONLY: analytic optics tests. REFERENCE: progressive unbiased accumulation.
// NO_NEE: emitters and sky reached by BSDF sampling only (MIS consistency test).
constexpr int GI=1, CAUSTICS=2, DISPERSION=4, DENOISE=8, SUN_ONLY=16, REFERENCE=32, NO_NEE=64, NRC=128, RESTIR=256, RESTIR_GI=512;
constexpr float FAR_RAY=320.f;
constexpr float PHOTON_SPAN=36.f;
constexpr float ALBEDO_CAP=.90f;
// Key light cones (0.27 / 0.26 degree angular radius), kept as 1 - cos: in float, cos itself has only ~180 ulps
// across the sun's cone, so cone tests on dot products and cones sampled from cos lost ~1.3% of the sun on the GPU
// (fast-math rounding put sampled directions just outside the tested cone; review 4).
constexpr float SUN_1MC=1.105e-5f, MOON_1MC=1.03e-5f;
constexpr float SUN_COS=1.f-SUN_1MC, MOON_COS=1.f-MOON_1MC;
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
    unsigned material,instance,quad,contact;
    bool leaf;      // foliage texel: ns is the leaf's own plane (leafNormal), the BSDF sides follow it (bsdf.cuh)
};
// Instance visibility: terrain has every bit; entity sections (real time: animated mobs, players, held items) only
// VIS_SECONDARY, so the real-time camera rays (mask VIS_PRIMARY) pass through them (vanilla rasterizes entities on
// top) while shadows, reflections, indirect light and held lights see them. Offline rays use 255 (all visible).
// VIS_LOOK (a ray-mask bit only, every terrain instance has it): rays that LOOK at the scene - the camera ray and its
// chain through dielectrics before the first scattering vertex, and connections to the camera. They see foliage as
// vanilla draws it; every other ray (light transport: shadows, bounces, light paths) sees the foliage light model
// (foliageTested). RAY_LIGHT is the mask of those.
constexpr unsigned VIS_PRIMARY=1u, VIS_SECONDARY=2u, VIS_LOOK=4u, RAY_LIGHT=255u&~VIS_LOOK;
// Material bit of kind-4 cutouts: leaf blocks (fancy leaves; Materials.java). kind() is unchanged (low byte).
constexpr unsigned FOLIAGE=1u<<8;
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
    optixTraverse(params.scene,o,d,.00015f,limit,0.f,mask,flags,0,1,0,length);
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
        const unsigned c=reinterpret_cast<const unsigned*>(params.atlas)[index];
        if((c>>24)>=96) { sum=sum+rgbaVertex(c); count+=1.f; }
    }
    return count;
}
#endif
#ifdef SPECTRALGI_OPTIX
extern "C" __global__ void __anyhit__trace() {
    unsigned i=optixGetPrimitiveIndex();
    const Quad& q=params.sections[optixGetInstanceId()][i>>1];
    if(kind(q.material)!=4 && !maskedEmitter(q.material)) return;
    if(kind(q.material)==4 && (q.material&FOLIAGE) && !params.foliageOff && !(optixGetRayVisibilityMask()&VIS_LOOK)) {
        const float3 o=optixGetObjectRayOrigin(), d=optixGetObjectRayDirection();
        if(!foliageTested(q,vec(o.x,o.y,o.z),vec(d.x,d.y,d.z),optixGetRayTmax(),__uint_as_float(optixGetPayload_0()))) { optixIgnoreIntersection(); return; }
    }
    float2 b=optixGetTriangleBarycentrics();
    float u,v; quadUv(q,i&1,b.x,b.y,u,v);
    const unsigned alpha=texel(u,v)>>24;
#ifdef SPECTRALGI_REALTIME
    if(kind(q.material)==4 && (q.material&FOLIAGE) && optixGetRayVisibilityMask()==(VIS_PRIMARY|VIS_LOOK) &&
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
    // metals: 230..237 predefined (their N, K reflectance TINTED by the albedo, as LabPBR specifies: the albedo then
    // tints the reflections instead of shading diffusely), 238..255 albedo as F0
    if(g<230) { f0=gray(g*(1.f/255.f)); diffuse=albedo; }
    else { f0=g<=237?labMetal(g)*albedo:albedo; diffuse=gray(0.f); }
    translucency=b>=65?.5f*(b-65)*(1.f/190.f):0.f;
}
// Medium beyond a face shared by two adjacent transmissive blocks (see boundary()). The mod writes it
// into the four vertex alpha bytes: the kind, then the three colour bytes of a material word. Vanilla's
// alpha (255) is not a medium kind, so unmarked quads read as 0.
SG unsigned contactOf(const Quad& q) {
    unsigned k=q.v[0].rgba>>24;
    if(!(k==1u || k==2u || k==3u || k==6u)) return 0u;
    return k|((q.v[1].rgba>>24)<<8)|((q.v[2].rgba>>24)<<16)|((q.v[3].rgba>>24)<<24);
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
    if(dielectric(m)) s.contact=contactOf(q);
    if(k==3 || k==6) return s;
    float u,t;
    quadUv(q,tri,v,w,u,t);
    unsigned tex=texel(u,t);
    V tint=rgbaVertex(a.rgba)*(1.f-v-w)+rgbaVertex(b.rgba)*v+rgbaVertex(c.rgba)*w;
    V srgb=rgbaVertex(tex)*tint;
#ifdef SPECTRALGI_REALTIME
    float leafLod=0.f;
    if(k==4 && (m&FOLIAGE) && !params.leafOff && !(params.flags&REFERENCE) && params.atlas) {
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
        // Glass, glass panes and stained glass (panes' edge strips included) are clean dielectrics:
        // vanilla's frame/streak texels are ignored (they read as an opaque white grid), stained
        // glass tints by absorption. Only tinted glass keeps its frame texels (alpha > .7) as film.
        if(m!=TINTED_GLASS) return s;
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
    if(k==4 && (m&FOLIAGE) && !params.leafOff) {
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
        s.leaf=true;
        // The leaf texture is what a leaf REFLECTS (vanilla shows it as the lit leaf); a real leaf transmits about as much
        // as it reflects (green: R ~ T ~ .1-.15). Reading the texture as reflection + transmission together halved the
        // reflected part: canopies read dark and grey next to vanilla's. Total = reflectance / (1 - translucency).
        if(s.translucency>0.f && s.translucency<1.f) {
            const float k=1.f/(1.f-s.translucency);
            s.albedo=vec(fminf(s.albedo.x*k,ALBEDO_CAP),fminf(s.albedo.y*k,ALBEDO_CAP),fminf(s.albedo.z*k,ALBEDO_CAP));
        }
    }
    return s;
}
SG unsigned materialOf(Hit h) { return params.sections[h.instance][h.primitive>>1].material; }
SG V cameraOrigin() { return read3(params.camera); }
SG V sun() { return unit(read3(params.camera+C_SUN)); }
SG float daylight() { return sat(params.camera[C_DAYLIGHT]); }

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
SG V sunIrradiance() { return vec(13.5f,SUN_ZENITH_G,11.4f)*sunTransmittance(sun().y)*daylight(); }
// Sky brightness with the sun's elevation (on top of daylight()): the clear sky keeps brightening until the sun is
// ~30 degrees up instead of reaching full brightness at 11 degrees, so dawn and dusk are dim and noon is bright.
SG float skyLevel(float sunY) { const float t=sat(sunY*2.f); return .3f+.7f*t*t*(3.f-2.f*t); }
// Moonlight at a game level (a physical full moon, .25 lx, would be ~700x darker: nothing could be seen).
SG V moonIrradiance() { return vec(.70f,.82f,1.10f)*(.022f*params.camera[C_MOON]); }
// The sun (or the moon at night) is a small cone light: E = perpendicular irradiance,
// radiance E/solid over the cone. `bend` is the air-side direction when the cone was
// refracted into water through a flat surface (zero otherwise).
struct KeyLight { V dir,E,bend; float cosMax,solid; bool sun; float oneMinusCos; };
SG KeyLight keyLight() {
    V s=sun();
    if(s.y>0.f) return {s,sunIrradiance(),gray(0.f),SUN_COS,2.f*PI*SUN_1MC,true,SUN_1MC};
    return {-s,moonIrradiance(),gray(0.f),MOON_COS,2.f*PI*MOON_1MC,false,MOON_1MC};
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
    k.oneMinusCos=k.solid*(.5f/PI);
    k.cosMax=1.f-k.oneMinusCos;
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
    V radiance=base*(.030f+.94f*day*skyLevel(s.y));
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
// Inside the cone: |d - axis|^2 = 2 (1 - cos) <= 2 oneMinusCos (the chord is computed to ~1e-5 relative; dot >= cosMax
// is not: one float ulp of cos is 0.5% of the cone's width).
SG bool inKeyCone(const KeyLight& k,V d) { const V c=d-k.dir; return dot3(c,c)<=2.f*k.oneMinusCos; }
SG V keyRadiance(const KeyLight& k,V d) {
    if(!inKeyCone(k,d) || (k.sun && d.y<-.015f)) return gray(0.f);
    return k.E*(1.f/k.solid);
}
// Radiance of a direction sampled from the cone (sampleKeyCone): inside by construction, no rim test.
SG V keyRadianceSampled(const KeyLight& k,V d) {
    if(k.sun && d.y<-.015f) return gray(0.f);
    return k.E*(1.f/k.solid);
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
#ifdef SPECTRALGI_OPTIX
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
#endif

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
    // Only texel-masked lamps have holes (the any-hit program removes the same texels from hits);
    // every texel of an unmasked lamp emits when a path hits it, so it must emit here as well.
    if(e.info.y>.5f && (t>>24)<96) return gray(0.f);
    V srgb=rgbaVertex(t)*rgbaVertex(__float_as_uint(e.info.z));
    return linear(srgb)*(e.info.x*emissionMask(srgb,e.info.y>.5f));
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
#ifdef SPECTRALGI_OPTIX
// Each grid cell keeps the LIGHT_SLOTS emitters with the largest power / distance^2
// from its centre (cells entirely behind a one-sided face skip it). Emitters outside a
// cell's list are reached only by BSDF sampling there, which MIS accounts for exactly.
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
    float weight[LIGHT_SLOTS]; unsigned index[LIGHT_SLOTS];
    int count=0;
    for(int i=0;i<params.emitterCount;++i) {
        const Emitter& e=params.emitters[i];
        V n=cross3(color3(e.edgeU),color3(e.edgeV)), d=c-emitterCenter(e);
        if(dot3(n,d)<-.5f*sqrtf(3.f)*size*sqrtf(dot3(n,n))) continue;
        float w=e.info.w/fmaxf(dot3(d,d),floor2);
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
#endif
SG float slotProbability(const LightSlot* slots,int k) { return slots[k].cdf-(k?slots[k-1].cdf:0.f); }
// Density per unit area with which light sampling from a point of that light-grid cell picks a
// point of the emitter face a BSDF path hit; 0 if the cell cannot select the face. Faces are
// matched by integer (instance, quad) identity, exact at any world coordinate.
SG float emitterAreaPdf(int cell,const Surface& hit) {
    if(cell<0) return 0.f;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k) {
        const Emitter& e=params.emitters[slots[k].index];
        if(__float_as_uint(e.ident.x)==hit.instance && __float_as_uint(e.ident.y)==hit.quad)
            return e.corner.w>0.f?slotProbability(slots,k)/e.corner.w:0.f;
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


// ---- helpers shared by the real-time walk and the offline integrators
SG Interface filmInterface(V dir,V ng) { return solveInterface(dir,dot3(dir,ng)<0.f?ng:-ng,1.f,FILM_IOR); }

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
constexpr float OPEN_VIEW=96.f;      // ... and the camera's own ray through open water (pathtrace.cu walk)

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
    if(kind(m)==3) { sigmaS=waterScattering(); sigmaT=extinction(m); g=.6f; return true; }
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
struct Scatter { Bsdf bsdf; V wo; float g; bool medium; int cell=-1; };   // cell: path-guide slot (offline, guide.cuh)

SG BsdfEval evalScatter(const Scatter& v,V wi) {
    if(v.medium) { float p=henyeyGreenstein(-dot3(v.wo,wi),v.g); return {gray(p),p,gray(0.f)}; }
    return evalBsdf(v.bsdf,v.wo,wi);
}

SG const float* wavePhase() { return params.wavePhase; }
SG V waterNormalAt(V n,V p,float time) { return waterNormal(n,p,time,params.wavePhase); }
SG Bsdf makeBsdf(const Surface& s,V wo) {
    Bsdf m;
    float side=dot3(wo,s.ng)>=0.f?1.f:-1.f;
    m.ng=s.ng*side; m.ns=s.ns*side; m.leaf=s.leaf;
    // A shading normal facing away from the viewer would leak light: fall back to ng. A leaf is two-sided: its
    // normal is turned towards the viewer instead (Bsdf::leaf).
    if(m.leaf) { if(dot3(m.ns,wo)<0.f) m.ns=-m.ns; }
    else if(dot3(m.ns,wo)<=1e-4f) m.ns=m.ng;
    m.diffuse=s.albedo; m.f0=s.f0; m.alpha=s.alpha; m.translucency=s.translucency;
    m.pSpec=specularProbability(m.diffuse,m.f0,dot3(m.ns,wo));
    return m;
}
// The surface with its original shading normal (no fallback), for transport evaluated from both ends: the
// fallback above depends on the direction a path arrived from, so a stored ns = ng would make the camera and the
// light end evaluate different BSDFs at the same vertex. The bidirectional core re-applies the fallback per
// evaluation from the camera-side direction (bidir::orient), which makes it one function of the direction pair.
SG Bsdf makeBsdfRaw(const Surface& s,V wo) {
    Bsdf m=makeBsdf(s,wo);
    m.ns=s.ns*(dot3(wo,s.ng)>=0.f?1.f:-1.f);
    return m;
}

// Karis' analytic fit of the split-sum specular albedo (DLSS guide input, NRC factorization).
SG V specularAlbedo(V f0,float roughness,float nv) {
    float r0=1.f-roughness, r1=.0425f-.0275f*roughness, r2=1.04f-.572f*roughness, r3=.022f*roughness-.04f;
    float a004=fminf(r0*r0,exp2f(-9.28f*nv))*r0+r1;
    return f0*(r2-1.04f*a004)+gray(fmaxf(0.f,1.04f*a004+r3));
}
