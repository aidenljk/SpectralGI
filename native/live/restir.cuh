#pragma once
// ---------------------------------------------------------------- ReSTIR DI (Bitterli et al. 2020), real time
// Lamps at the camera-visible (primary) surface: every pixel draws restirCandidates (4) candidates as light sampling
// does (its light-grid cell's slots), keeps one by RIS, reuses the reservoir of the same surface in the previous frame
// (temporal, M capped at restirCap (20) x candidates, unbiased 1/Z normalisation), then shades the survivor with one
// shadow ray (walk). The target is the unshadowed contribution in area measure and is zero for lamps outside the
// pixel's cell slots, so the strategy covers exactly the lamps light sampling covers there; it owns their light at the
// primary vertex (BSDF-sampled hits of those lamps from it get weight 0, all others keep their weights). The reference
// mode (flag 32) never uses it. Spatial reuse (__raygen__restir) and visibility reuse exist as test modes
// (Params.restirMode): measured, spatial reuse raised the per-frame error and visibility reuse darkened the image.
SG bool lampInCell(int cell,int light) {
    if(cell<0 || light<0) return false;
    if(params.groupedLights) return light<params.emitterCount;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k) if(int(slots[k].index)==light) return true;
    return false;
}
SG bool lampPoint(const ReservoirDI& r,V p,LampPoint& s) {
    if(r.light<0 || r.light>=params.emitterCount) return false;
    return onLamp(params.emitters[r.light],p,params.camera[C_UNDERWATER]>.5f,r.r0,r.r1,r.r2,s);
}
SG float restirTarget(const Scatter& v,int cell,const ReservoirDI& r,V p) {
    if(!lampInCell(cell,r.light)) return 0.f;
    LampPoint s;
    if(!lampPoint(r,p,s)) return 0.f;
    const BsdfEval e=evalScatter(v,s.wi);
    return fmaxf(luminance(e.value*s.L),0.f)*s.projection;
}
struct ResBuild { ReservoirDI r; float wsum; };
SG ResBuild resStart() { ResBuild b; b.r={-1,0.f,0.f,0.f,0.f,0.f,0.f,0.f}; b.wsum=0.f; return b; }
SG void resAdd(ResBuild& b,const ReservoirDI& c,float target,float w,float M,unsigned& seed) {
    b.r.M+=M;
    if(!(w>0.f) || !isfinite(w)) return;
    b.wsum+=w;
    if(random01(seed)*b.wsum<w) { b.r.light=c.light; b.r.r0=c.r0; b.r.r1=c.r1; b.r.r2=c.r2; b.r.target=target; }
}
// Unbiased normalisation (1/Z, Bitterli et al. 2020 Alg. 6): W = wsum / (Z target(y)) with Z the candidate count M of
// the combined reservoirs whose domain contains y. Dividing by the total M instead darkened the image by ~1.3% where
// neighbours or the previous frame sit in another light-grid cell (lamps outside their slots: they could never have
// produced y, yet their candidates counted).
SG ReservoirDI resEnd(const ResBuild& b,float Z) {
    ReservoirDI r=b.r;
    r.W=r.light>=0 && r.target>0.f && Z>0.f?b.wsum/(Z*r.target):0.f;
    if(!(r.W>0.f) || !isfinite(r.W)) { r.light=-1; r.W=0.f; }
    return r;
}
// Whether a pixel whose primary surface is (q, n) in light-grid cell `cell` can produce lamp sample y (its target is
// non-zero there, up to the BSDF itself): the lamp is in the cell's slots, faces q, and lies above the surface - or on
// either side of a translucent surface (foliage transmits: its target is non-zero for lamps behind it). n.w > 0 marks
// translucency (restirNormal). Testing "above" only for leaves left the previous frame's candidates out of Z whenever a
// lamp behind the leaf was kept, although their weights were in the sum: up to (4 + 80) / 4 = 21x too bright (white
// leaves next to lamps; the OptiX denoiser smeared them into white sheets).
SG bool restirDomain(V q,F4 n,int cell,const ReservoirDI& r,const LampPoint& y) {
    if(!lampInCell(cell,r.light)) return false;
    LampPoint at=y;
    if(!projectLamp(params.emitters[r.light],q,params.camera[C_UNDERWATER]>.5f,at)) return false;
    return dot3(vec(n.x,n.y,n.z),at.wi)>0.f || n.w>0.f;
}
// Two primary surfaces are close enough to share lamp samples: normals within ~25 degrees, the other point within 2%
// of the distance off this surface's plane and the distances within 10%.
SG bool restirSimilar(V p,V n,float dist,F4 g,F4 gn) {
    if(!(g.w>0.f)) return false;
    if(dot3(n,vec(gn.x,gn.y,gn.z))<.9f) return false;
    if(fabsf(g.w-dist)>.1f*dist) return false;
    return fabsf(dot3(n,vec(g.x,g.y,g.z)-p))<.02f*dist+.01f;
}
SG void restirInvalid(int at) {
    params.restirGeom[at]=F4{0.f,0.f,0.f,-1.f};
    if(params.restirTemporal) params.restirTemporal[at]=ReservoirDI{-1,0.f,0.f,0.f,0.f,0.f,0.f,0.f};
}

// ---------------------------------------------------------------- ReSTIR GI (Ouyang et al. 2021), real time
// The light the primary surface x1 receives from the DIFFUSE LOBE of the surface x2 its BSDF sample reaches straight
// (nothing in between, no medium vertex) is resampled: the walk computes, for its own continuation, x2's outgoing
// diffuse-lobe radiance towards x1 (direct light at x2 plus everything its continuation brings, through that lobe) and
// hands it over instead of adding it (giCandidate); the GI pass combines that candidate with the previous frame's
// reservoir of the same surface and shades the survivor. All other light (x1's direct light, x2's emission and specular
// lobe, paths through glass / water / a medium vertex, ...) stays with the walk, so the techniques partition the paths.
// Reconnection at x2 is exact for that lobe: in area measure the shift keeps x2 (Jacobian 1), and the lobe's value
// depends on the outgoing direction only through coupling(ns.wo). For rough diffuse this is just the separable
// base in rough_diffuse.cuh. Additional angular terms stay with the walk. The factor is what the
// stored Dt leaves out; x2's light samples and continuation keep their own sampling densities (any wo is integrated
// correctly with them, and their MIS weights were computed with one consistent pair). Domain of a pixel: x2 in front of
// both normals' sides for this x1, no shading-normal fallback at x2 for this direction (makeBsdf), x1's BSDF non-zero,
// x2 visible straight from x1 (nothing at all in between). Spatio-temporal reuse with pairwise MIS (__raygen__restirGi).
SG unsigned octPack(V n) { return octEncode<16>(n); }
SG V octUnpack(unsigned w) { return octDecode<16>(w); }
SG ReservoirGI giEmpty() { ReservoirGI r{}; return r; }
// x2 on a leaf: the lowest bit of its packed shading normal (1/65535 of the octahedral u coordinate). Exact reconnection
// needs reflection = transmission (translucency .5, the vanilla-leaf default of PbrAtlas): see the walk.
SG bool giLeafExact(const Bsdf& m) { return m.leaf && !foliage::profile(m) && m.layer.transmission()>=.499f; }
SG unsigned giPackNs(V ns,bool leaf) { return (octPack(ns)&~1u)|(leaf?1u:0u); }
SG bool giLeaf(const ReservoirGI& r) { return r.ns&1u; }
SG unsigned short f2h(float f) { unsigned short h; asm("cvt.rn.f16.f32 %0, %1;" : "=h"(h) : "f"(f)); return h; }
SG float h2f(unsigned short h) { float f; asm("cvt.f32.f16 %0, %1;" : "=f"(f) : "h"(h)); return f; }
SG void giSetDt(ReservoirGI& r,V dt,float M) {
    r.dt0=unsigned(f2h(fminf(dt.x,65000.f)))|(unsigned(f2h(fminf(dt.y,65000.f)))<<16);
    r.dt1=unsigned(f2h(fminf(dt.z,65000.f)))|(unsigned(f2h(fminf(M,65000.f)))<<16);
}
SG V giDt(const ReservoirGI& r) { return vec(h2f(r.dt0&65535u),h2f(r.dt0>>16),h2f(r.dt1&65535u)); }
SG float giM(const ReservoirGI& r) { return h2f(r.dt1>>16); }
SG float length3(V v) { return sqrtf(dot3(v,v)); }
SG unsigned pack8(V c,float a) {
    const auto q=[](float x) { return unsigned(fminf(255.f,fmaxf(0.f,x*255.f+.5f))); };
    return q(c.x)|(q(c.y)<<8)|(q(c.z)<<16)|(q(a)<<24);
}
SG V unpack8(unsigned w,float& a) {
    a=float(w>>24)*(1.f/255.f);
    return vec(float(w&255u),float((w>>8)&255u),float((w>>16)&255u))*(1.f/255.f);
}
// Walk scratch in the candidate's x1 fields (the GI pass fills those from the home surface afterwards): target = the
// candidate density (BSDF pdf x survival at x1, then x cos2 / d^2 x no-scatter at x2), x1..z1 = 1 / (throughput at x2 x
// coupling(ns2.wo2)) per channel, n1g / n1s / diffuse1 = x2's own diffuse-lobe light (pixel units, float bits).
SG void giScratchStart(ReservoirGI& r,float pdf) { r.target=pdf; }
SG float giScratchPdf(const ReservoirGI& r) { return r.target; }
SG void giScratchArrive(ReservoirGI& r,float pdf,V invT) {
    r.target=pdf; r.x1=invT.x; r.y1=invT.y; r.z1=invT.z; r.n1g=r.n1s=r.diffuse1=0u;   // (0u = 0.f)
}
SG V giScratchLocal(const ReservoirGI& r) { return vec(__uint_as_float(r.n1g),__uint_as_float(r.n1s),__uint_as_float(r.diffuse1)); }
SG void giScratchAdd(ReservoirGI& r,V c) {
    const V l=giScratchLocal(r)+c;
    r.n1g=__float_as_uint(l.x); r.n1s=__float_as_uint(l.y); r.diffuse1=__float_as_uint(l.z);
}
// The primary surface a reservoir belongs to: point and BSDF (for other pixels' MIS weights).
SG void giHome(ReservoirGI& r,V p,const Bsdf& m) {
    r.x1=p.x; r.y1=p.y; r.z1=p.z; r.n1g=octPack(m.ng); r.n1s=octPack(m.ns);
    // The lowest three bits of the stored home shading normal hold
    // the colour response. A measured leaf can be a receiver at x1.
    // Keep its nonseparable x2 contribution on the ordinary walk.
    if(m.leaf) r.n1s=(r.n1s&~7u)|foliage::profile(m);
    // translucency <= .5 (decodeSpec); a leaf (Bsdf::leaf) is marked by + .5
    r.diffuse1=pack8(m.diffuse,m.layer.transmission()+(m.leaf?.5f:0.f)); r.f01=pack8(m.f0,sqrtf(fmaxf(m.alpha,0.f)));
}
// The BSDF of a reservoir's x1 as other pixels evaluate it (8-bit parameters, seen from `eye`: the camera of the frame
// that wrote it). The same function gives the stored target, so every MIS weight uses one target function per input.
SG Scatter giHomeScatter(const ReservoirGI& r,V eye) {
    Scatter v{}; v.medium=false; v.g=0.f;
    v.bsdf.exterior=params.liveMedium;
    float t,a;
    v.bsdf.diffuse=unpack8(r.diffuse1,t);
    v.bsdf.leaf=t>.502f; v.bsdf.layer.share=v.bsdf.leaf?t-.5f:t;
    if(v.bsdf.leaf) v.bsdf.response=foliage::response(r.n1s&7u);
    v.bsdf.f0=unpack8(r.f01,a); v.bsdf.alpha=a*a;
    v.bsdf.granular=roughDiffuse(v.bsdf);
    v.bsdf.ng=octUnpack(r.n1g); v.bsdf.ns=octUnpack(r.n1s);
    v.wo=unit(eye-vec(r.x1,r.y1,r.z1));
    if(v.bsdf.leaf && dot3(v.bsdf.ns,v.wo)<0.f) v.bsdf.ns=-v.bsdf.ns;
    v.bsdf.pSpec=specularProbability(v.bsdf,dot3(v.bsdf.ns,v.wo),v.wo);
    return v;
}
// Unshadowed integrand of a GI sample at the primary vertex v (x1 = p in medium m), RGB, area measure at x2:
// f1d |cos1| x cos2 / d^2 x transmittance x coupling(ns2.wo2) Dt. Zero outside the pixel's domain (see above).
// f1d: x1's DIFFUSE part only (diffuse + translucent lobes). Reusing samples through x1's specular lobe made reflections
// on polished / smooth / glazed blocks a resampled, neighbour- and history-reused estimate: blurred, lagging behind the
// view, changing from frame to frame. The specular share of the same light stays with the walk (path traced, see walk).
SG V giIntegrand(const Scatter& v,V p,unsigned m,const ReservoirGI& r,V& wi,float& dist) {
    const V x2=vec(r.x,r.y,r.z), delta=x2-p;
    const float d2=dot3(delta,delta);
    if(!(d2>1e-8f)) return gray(0.f);
    dist=sqrtf(d2); wi=delta*(1.f/dist);
    float c2=-dot3(octUnpack(r.ng),wi), nv2=-dot3(octUnpack(r.ns),wi);
    if(giLeaf(r)) nv2=fabsf(nv2);          // two-sided leaf with reflection = transmission
    if(c2<=0.f || nv2<=1e-4f) return gray(0.f);
    const BsdfEval e=evalScatter(v,wi);
    if(maximum(e.diffuse)<=0.f) return gray(0.f);
    V sS,sT; float g;
    V tr=scatteringMedium(m,sS,sT,g)?mediumTransmittance(m,dist):segmentBeer(m,dist);
    if(liveFog::active(m)) tr=tr*liveFog::transmission(p,wi,dist,m);
    return e.diffuse*tr*giDt(r)*(c2/d2*coupling(nv2));
}

// Shading a temporally stable reservoir with today's independent visibility ray
// still reuses the *same* point on the emitter, often for tens of frames. This
// turns partial occlusion into static salt-and-pepper noise under reconstruction.
// Permute the reprojection bijectively inside randomly translated tiles. The
// receiver and the shadow segment remain exact. Only the proposal comes from a
// neighbour, and the same geometry and 1/Z support tests apply to that neighbour.
SG void lampHistoryPixel(int& x,int& y,unsigned frame,int mode) {
    const int mask=(mode&128)?7:3;
    const unsigned h=hash32(frame^0x1357153du);
    const int dx=int(h&unsigned(mask)), dy=int((h>>3)&unsigned(mask));
    const unsigned tile=unsigned((x+dx)&~mask)+0x27d4eb2fu*unsigned((y+dy)&~mask);
    const unsigned key=hash32(tile^h);
    const int sx=int(key&unsigned(mask)), sy=int((key>>3)&unsigned(mask));
    x=((x+dx)^sx)-dx;
    y=((y+dy)^(sx==0 && sy==0?mask:sy))-dy;
}
// ReSTIR DI, camera pass: initial candidates at the primary surface and the temporal reuse; leaves the surface for the
// spatial pass and the next frame.
SG void restirCamera(int at,const Hit& h,const Surface& first,V dir,unsigned seed) {
    const Bsdf m=makeBsdf(first,-dir,params.liveMedium);
    Scatter v; v.bsdf=m; v.wo=-dir; v.medium=false; v.g=0.f;
    const V p=first.point;
    const int cell=lightCellOf(p);
    ResBuild b=resStart();
    if(cell>=0) {
        const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
        for(int i=0;i<params.restirCandidates;++i) {
            const float z=random01(seed);
            const float u=(params.restirMode&256)?fminf(.99999994f,(i+z)/params.restirCandidates):z;
            float choice;
            const int face=sampleLocalLight(slots,u,seed,choice);
            ReservoirDI c{face,random01(seed),random01(seed),random01(seed),0.f,0.f,0.f,0.f};
            float target=0.f, w=0.f;
            if(c.light>=0) {
                LampPoint s;
                if(lampPoint(c,p,s)) {
                    const BsdfEval e=evalScatter(v,s.wi);
                    target=fmaxf(luminance(e.value*s.L),0.f)*s.projection;
                    const float pA=choice/params.emitters[c.light].corner.w;   // area density
                    w=pA>0.f?target/pA:0.f;
                }
            }
            resAdd(b,c,target,w,1.f,seed);
        }
    } else b.r.M=float(params.restirCandidates);
    // Visibility reuse (Bitterli et al. 2020): the kept candidate is tested with one ray; behind an opaque occluder it is
    // dropped (W = 0, its candidate count stays), so the reused reservoirs carry lamps that are actually visible.
    // Transmissive occluders (glass, water, films) keep it: the walk's shadow ray resolves those connections.
    if(b.r.light>=0 && (params.restirMode&1)) {
        LampPoint s;
        if(lampPoint(b.r,p,s) && !s.turns) {
            const V start=offsetPoint(p,first.ng,s.wi);
            const V seg=offsetPoint(s.point,s.normal,-s.wi)-start;
            const float len=sqrtf(dot3(seg,seg));
            if(len>1e-5f) {
                const Hit o=trace(start,seg*(1.f/len),len);
                if(o.t>=0.f && !transmissive(materialOf(o))) { b.r.light=-1; b.wsum=0.f; }
            }
        }
    }
    const float Minit=b.r.M;
    // temporal: the same surface in the previous frame (motion by reprojection of the point)
    float px,py, Mprev=0.f; F4 pg{0.f,0.f,0.f,-1.f}, pn{0.f,0.f,0.f,0.f};
    if((params.restirMode&8) && params.restirPrev && params.restirPrevValid && params.historyValid && previousPixel(p,false,px,py)) {
        int ix=int(floorf(px)), iy=int(floorf(py));
        if(params.restirMode&64) lampHistoryPixel(ix,iy,unsigned(params.frame),params.restirMode);
        if(ix>=0 && iy>=0 && ix<params.prevWidth && iy<params.prevHeight) {
            const int j=iy*params.prevWidth+ix;
            pg=params.restirPrevGeom[j]; pn=params.restirPrevNormal[j];
            if(restirSimilar(p,m.ns,h.t,pg,pn)) {
                ReservoirDI r=params.restirPrev[j];
                Mprev=fminf(r.M,params.restirCap*float(params.restirCandidates));
                const float t=restirTarget(v,cell,r,p);
                resAdd(b,r,t,t*r.W*Mprev,Mprev,seed);
            }
        }
    }
    float Z=Minit;
    if(!(params.restirMode&4)) Z=b.r.M;
    else if(Mprev>0.f && b.r.light>=0) {
        LampPoint y;
        if(lampPoint(b.r,p,y) && restirDomain(vec(pg.x,pg.y,pg.z),pn,lightCellOf(vec(pg.x,pg.y,pg.z)),b.r,y)) Z+=Mprev;
    }
    params.restirTemporal[at]=resEnd(b,Z);
    params.restirGeom[at]=four(p,h.t);
    params.restirNormal[at]=four(m.ns,m.layer.transmission());
    unsigned* hw=params.restirHit+4*size_t(at);
    hw[0]=__float_as_uint(h.t); hw[1]=h.primitive; hw[2]=h.instance; hw[3]=h.uv;
}
// The primary surface alone (ReSTIR GI without ReSTIR DI): what the reuse passes and the next frame need.
SG void restirSurface(int at,const Hit& h,const Surface& first,V dir) {
    params.restirGeom[at]=four(first.point,h.t);
    { const Bsdf m=makeBsdf(first,-dir,params.liveMedium); params.restirNormal[at]=four(m.ns,m.layer.transmission()); }
    unsigned* hw=params.restirHit+4*size_t(at);
    hw[0]=__float_as_uint(h.t); hw[1]=h.primitive; hw[2]=h.instance; hw[3]=h.uv;
}
// ReSTIR GI pass (after the walk): the frame's candidate of this pixel (the walk's own continuation) and previous-frame
// reservoirs (the reprojected pixel and random similar neighbours), resampled with pairwise MIS over targets that
// include the visibility of x2 from each x1. The survivor is shaded into accum and kept for the next frame.
// Measured (GiCheck, raw per-frame radiance vs a 6000-frame reference, relative L1): sunlit room lit through a ceiling
// opening 1.12 (no GI reuse) / .82 temporal / .45 + 2 neighbours / .40 + 4; open sunlit floor .159 / .137 / .140 / .141;
// means within 0.2% everywhere. (The 1/Z normalisation instead of MIS was unbiased in theory but, with neighbours whose
// targets differ, produced outliers: +7.6% in one region of the open scene, -0.7..-2% overall in the room.)
extern "C" __global__ void __raygen__restirGi() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    const F4 T1=params.giThroughput[at];
    const F4 g=params.restirGeom[at];
    if(!(T1.w>0.f) || !(g.w>0.f)) { params.giCurrent[at]=giEmpty(); return; }
    const unsigned* hw=params.restirHit+4*size_t(at);
    const Hit h={__uint_as_float(hw[0]),hw[1],hw[2],hw[3]};
    // the camera pass's sample position (never the reference mode here: the frame's DLSS jitter or the centre)
    const float jx=params.dlssOn?params.jitter[0]:.5f, jy=params.dlssOn?params.jitter[1]:.5f;
    const V eye=cameraOrigin(), dir=rayDirection(params.camera,id.x+jx,id.y+jy);
    const Surface s=unpack(h,eye,dir);
    Scatter v; v.bsdf=makeBsdf(s,-dir,params.liveMedium); v.wo=-dir; v.medium=false; v.g=0.f;
    const V p=s.point;
    const unsigned medium=params.liveMedium;
    unsigned seed=hash32(unsigned(at)*0x2c1b3c6du^hash32(unsigned(params.frame)*0x297a2d39u+0x51633e2du));
    const ReservoirGI cand=params.giCandidate[at];
    // Inputs: the canonical candidate c (this frame's walk, confidence 1) and k previous-frame reservoirs: the reprojected
    // pixel (temporal, giMode & 1) and giNeighbours random pixels within giRadius of it (giMode & 2) whose surfaces are
    // similar. Pairwise MIS (Lin et al. 2022, GRIS): the canonical technique is split into k copies, each paired with one
    // reused input i under the balance heuristic with confidences (c_i = M_i, c_c / k), the pair's share being
    // (c_i + c_c / k) / C; the weights of all inputs sum to one at every sample (unbiased) and only need the targets
    // p_c(X_i) and p_i(X_c): 2k evaluations, each with the visibility of x2 from that x1 (one ray). Every target includes
    // that visibility: only x2 visible from an x1 can be produced there.
    constexpr int GI_REUSE=1+8;
    int idx[GI_REUSE]; float Mi[GI_REUSE], tci[GI_REUSE], tii[GI_REUSE], tic[GI_REUSE];
    int k=0;
    float px,py;
    if(params.giPrev && params.giPrevValid && params.historyValid && previousPixel(p,false,px,py)) {
        const int reuse=((params.giMode&1)?1:0)+((params.giMode&2)?params.giNeighbours:0);
        for(int t=0;t<reuse;++t) {
            float qx=px, qy=py;
            if(t>0 || !(params.giMode&1)) {
                const float r=params.giRadius*sqrtf(random01(seed)), phi=2.f*PI*random01(seed);
                qx+=r*cosf(phi); qy+=r*sinf(phi);
            }
            const int ix=int(floorf(qx)), iy=int(floorf(qy));
            if(ix<0 || iy<0 || ix>=params.prevWidth || iy>=params.prevHeight) continue;
            const int j=iy*params.prevWidth+ix;
            bool dup=false;
            for(int e=0;e<k;++e) dup|=idx[e]==j;
            if(dup || !restirSimilar(p,v.bsdf.ns,h.t,params.restirPrevGeom[j],params.restirPrevNormal[j])) continue;
            const float M=fminf(giM(params.giPrev[j]),params.giCap);
            if(!(M>0.f)) continue;
            idx[k]=j; Mi[k]=M; tci[k]=tii[k]=tic[k]=0.f; ++k;
        }
    }
    // the canonical sample's own target (visible by construction)
    float tcc=0.f;
    {
        V wi; float dist;
        if(cand.W>0.f) tcc=fmaxf(luminance(giIntegrand(v,p,medium,cand,wi,dist)),0.f);
    }
    // 2k targets, one trace call site: steps 0..k-1 p_c(X_i) (from this x1), k..2k-1 p_i(X_c) (from x1_i)
    for(int step=0;step<2*k;++step) {
        const bool own=step<k;
        const int e=own?step:step-k;
        const ReservoirGI r=params.giPrev[idx[e]];
        V o=gray(0.f), d=gray(0.f), x2=gray(0.f); float want=-1.f, t=0.f;
        if(own) {
            if(r.W>0.f) {
                V wi; float dist;
                t=fmaxf(luminance(giIntegrand(v,p,medium,r,wi,dist)),0.f);
                if(t>0.f) { o=offsetPoint(p,v.bsdf.ng,wi); d=wi; x2=vec(r.x,r.y,r.z); }
                tii[e]=r.target;           // the input's own target of its sample, stored with it
            }
        } else if(tcc>0.f) {
            const Scatter home=giHomeScatter(r,read3(params.previous));
            const V q=vec(r.x1,r.y1,r.z1);
            V wi; float dist;
            t=fmaxf(luminance(giIntegrand(home,q,medium,cand,wi,dist)),0.f);
            if(t>0.f) { o=offsetPoint(q,home.bsdf.ng,wi); d=wi; x2=vec(cand.x,cand.y,cand.z); }
        }
        if(t>0.f) {
            // occlusion only (any hit short of x2 ends the ray): nothing in between = visible
            want=length3(x2-o);
            const float limit=want-(.002f*want+.02f);
            if(limit>0.f) {
                const Hit th=trace(o,d,limit,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT);
                if(th.t>=0.f) t=0.f;
            }
        }
        if(own) tci[e]=t; else tic[e]=t;
    }
    // MIS weights and streaming selection
    float C=1.f;
    for(int e=0;e<k;++e) C+=Mi[e];
    const float cc=k>0?1.f/float(k):1.f;      // the canonical copy's confidence in each pair
    float wsum=0.f;
    int kept=-1;                              // -1 none, k canonical, 0..k-1 reused input
    float keptT=0.f;
    if(tcc>0.f) {
        float m=0.f;
        if(k==0) m=1.f;
        else for(int e=0;e<k;++e) {
            const float share=(Mi[e]+cc)/C, den=Mi[e]*tic[e]+cc*tcc;
            m+=den>0.f?share*cc*tcc/den:0.f;
        }
        const float w=m*tcc*cand.W;
        if(w>0.f && isfinite(w)) { wsum=w; kept=k; keptT=tcc; }
    }
    for(int e=0;e<k;++e) {
        if(!(tci[e]>0.f)) continue;
        const ReservoirGI r=params.giPrev[idx[e]];
        const float share=(Mi[e]+cc)/C, den=Mi[e]*tii[e]+cc*tci[e];
        const float m=den>0.f?share*Mi[e]*tii[e]/den:0.f;
        const float w=m*tci[e]*r.W;
        if(w>0.f && isfinite(w)) {
            wsum+=w;
            if(random01(seed)*wsum<w) { kept=e; keptT=tci[e]; }
        }
    }
    ReservoirGI out=kept==k?cand:kept>=0?params.giPrev[idx[kept]]:giEmpty();
    giSetDt(out,giDt(out),C);
    giHome(out,p,v.bsdf);
    out.target=0.f;
    if(kept>=0) {             // this x1's target of the kept sample as the next frame evaluates it (visible: kept)
        V wi; float dist;
        out.target=fmaxf(luminance(giIntegrand(giHomeScatter(out,eye),p,medium,out,wi,dist)),0.f);
    }
    if(kept>=0) {
        V wi; float dist;
        const V F=giIntegrand(v,p,medium,out,wi,dist);
        out.W=keptT>0.f?wsum/keptT:0.f;
        if(!(out.W>0.f) || !isfinite(out.W)) out.W=0.f;
        const V c=finite3(color3(T1)*F*out.W);
        F4& a=params.accum[at];
        a.x+=c.x; a.y+=c.y; a.z+=c.z;
        if(params.accumDiffuse && params.accumDiffuse[at].w>0.f) {
            // the classic denoiser's demodulated diffuse part: all of it (the GI sample goes through x1's diffuse lobe)
            F4& ad=params.accumDiffuse[at];
            ad.x+=c.x; ad.y+=c.y; ad.z+=c.z;
        }
    } else out.W=0.f;
    params.giCurrent[at]=out;
}
// ReSTIR DI, spatial pass (test mode 16, between the camera and walk passes): this pixel's reservoir and those of
// restirNeighbours random neighbours within restirRadius pixels whose primary surfaces are similar, re-targeted at
// this pixel's BSDF.
extern "C" __global__ void __raygen__restir() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    const F4 g=params.restirGeom[at];
    if(!(g.w>0.f)) { params.restirFinal[at]=ReservoirDI{-1,0.f,0.f,0.f,0.f,0.f,0.f,0.f}; return; }
    const unsigned* hw=params.restirHit+4*size_t(at);
    const Hit h={__uint_as_float(hw[0]),hw[1],hw[2],hw[3]};
    const float jx=params.dlssOn?params.jitter[0]:.5f, jy=params.dlssOn?params.jitter[1]:.5f;
    const V eye=cameraOrigin(), dir=rayDirection(params.camera,id.x+jx,id.y+jy);
    const Surface s=unpack(h,eye,dir);
    Scatter v; v.bsdf=makeBsdf(s,-dir,params.liveMedium); v.wo=-dir; v.medium=false; v.g=0.f;
    const V p=s.point, n=v.bsdf.ns;
    const int cell=lightCellOf(p);
    unsigned seed=hash32(unsigned(at)*0x9e3779b9u^hash32(unsigned(params.frame)*0x7feb352du+0x3c6ef372u));
    ResBuild b=resStart();
    float Ms[9]; int idx[9]; int used=0;
    {
        const ReservoirDI r=params.restirTemporal[at];
        const float t=restirTarget(v,cell,r,p);
        resAdd(b,r,t,t*r.W*r.M,r.M,seed);
        Ms[used]=r.M; idx[used++]=at;
    }
    for(int i=0;i<((params.restirMode&16)?min(params.restirNeighbours,8):0);++i) {
        const float rad=params.restirRadius*sqrtf(random01(seed)), phi=2.f*PI*random01(seed);
        const int x=int(id.x)+int(rad*cosf(phi)), y=int(id.y)+int(rad*sinf(phi));
        if(x<0 || y<0 || x>=params.width || y>=params.height || (x==int(id.x) && y==int(id.y))) continue;
        const int j=y*params.width+x;
        if(!restirSimilar(p,n,g.w,params.restirGeom[j],params.restirNormal[j])) continue;
        const ReservoirDI r=params.restirTemporal[j];
        const float t=restirTarget(v,cell,r,p);
        resAdd(b,r,t,t*r.W*r.M,r.M,seed);
        Ms[used]=r.M; idx[used++]=j;
    }
    // Z: candidate counts of the combined reservoirs whose pixels could have produced the kept sample
    float Z=0.f;
    if(b.r.light>=0) {
        LampPoint y;
        if(lampPoint(b.r,p,y)) {
            Z=Ms[0];                                   // this pixel: its target is non-zero (the sample was kept)
            for(int k=1;k<used;++k) {
                const F4 q=params.restirGeom[idx[k]], qn=params.restirNormal[idx[k]];
                const V qp=vec(q.x,q.y,q.z);
                if(restirDomain(qp,qn,lightCellOf(qp),b.r,y)) Z+=Ms[k];
            }
        }
    }
    params.restirFinal[at]=resEnd(b,(params.restirMode&4)?Z:b.r.M);
}
