#pragma once
// Camera-chain wavelength reconnection (offline path tracer, path-traced tiles of the Adaptive integrator).
//
// A camera ray that refracts into water before its first scattering vertex used to collapse to the hero wavelength
// (x NW, the other three dropped): with water dispersion every pixel behind a water surface then saw one wavelength per
// sample, and its colour noise dominated scenes such as a coast seen from above (twin relMSE .062 vs .018 without
// water dispersion). Here the hero's path is camera -> s0 (water surface) -> x1 (first scattering vertex: a surface
// behind the water or a collision in it), and every other wavelength k of the packet is RECONNECTED to the same x1:
// its own refracted path camera -> s_k -> x1 (Newton's method on the surface point s_k, the wave normal included), seen
// from its own film point p_k. From x1 on all four wavelengths share one path (light sampling, merging, continuation),
// so the deep part of the path keeps its four wavelengths.
//
// Condition on the unordered wavelength packet and its integration weights. All NW cyclic choices of hero
// are equiprobable, including for balancedPacket (a wavelength can belong to many different packets).
// The per-lane spectral weight remains attached to its wavelength for each rotation. For hero k the density of x1 is
//   q(p_k) D_k A_k B_k P_k,
// q = film sampling density of the path-traced pixels at p_k (their k samples x normalised pixel filter), D_k = |dp/dx1|
// of lane k's camera -> surface -> x1 mapping (area measure on a surface, volume measure in the medium), A_k = the
// probability of crossing the air to s_k (haze and fog free flight), B_k the refraction probability (1 when the direct
// solar reflection gets its own branch, otherwise 1 - F_k), P_k = the free
// flight's probability of reaching x1 (surface) or its collision density there (medium) under the uniform 4-lane
// mixture this segment is sampled with. Balance heuristic over the hero choices:
//   weight of lane m = NW D_m T_m / sum_k q(p_k) D_k A_k B_k P_k,
// T_m = lane m's own air transmittance, (1 - F_m) eta_m^2 and water transmittance (x sigma_s at a medium vertex), and
// lane m's contributions are SPLATTED at p_m with the pixel filter (path-traced pixels only, __raygen__tilePT ->
// reconImage -> __raygen__reconFold). With no dispersion every lane gives the ordinary path-tracing weight.
// The roots must form a family that every member reproduces (canonical anchor closure, reconResolve), else the sample
// keeps the old collapse. That property belongs to the root set, not to the hero that found it, so each path is either
// always reconnected or always collapsed (near caustic folds of the waves, where one film point maps to several roots). Lanes whose camera -> s_k or s_k -> x1 segment is blocked, or whose film point
// lies outside every path-traced pixel, have no path (weight 0, not in the sum). The visibility rays run after the
// sample (reconValidate, from __raygen__tilePT where few values are live): the sample carries provisional weights over
// all lanes and the accumulators are rescaled to the true sum then.
// Costs (pool seen from above, all tiles path-traced, 160x100): values kept in registers across optixTrace are saved
// and restored at every trace, so the per-sample state lives in memory (ReconMem); validation from inside the path
// loop, per-photon spectra and all-lane evaluation of single-wavelength photons were the other measured costs.
// Not used by the CPU workers (their PATH estimator keeps the collapse), nor in the PATH / BRANCHED integrators.

// (ReconStart, LaneWo, ReconMem: offline.cuh, before NoPtMerge)

SG void laneAdd(SP& acc,const SP& s,const Wavelengths& w) {
#pragma unroll
    for(int i=0;i<NW;++i) if(w.pdf[i]>0.f) {
        const float v=s.v[i]/w.pdf[i];
        if((__float_as_uint(v)&0x7f800000u)!=0x7f800000u) acc.v[i]+=v;
    }
}
SG V laneRgb(float a,float lambda) { return xyzToRgbE(observerXYZ(lambda)*(a*(1.f/(NW*CIE_Y_INTEGRAL)))); }

// Normal fallback is view dependent. Near grazing incidence some
// wavelengths use the normal map while others use the geometric normal.
// A sole hero proposal can have zero density where a sibling scatters.
SG V laneNormal(const Bsdf& b,V raw,V wo) {
    if(b.leaf) return dot3(raw,wo)>=0.f?raw:-raw;
    return dot3(raw,wo)>1e-4f?raw:b.ng;
}

// One surface continuation, drawn from the same equal-weight mixture
// evaluated below for both NEE and continuation MIS. Use two otherwise
// discarded bits of the component draw. Keep pSpec and the next two
// random dimensions unchanged. The analytic phase laws have full support.
SG bool sampleWalkBsdf(const Scatter& v,const LaneWo* lanes,unsigned& seed,V& wi) {
    static_assert(NW==1 || NW==4,"The proposal uses a power-of-two lane count");
    const unsigned bits=randomWord(seed);
    const float u=float(bits>>8)*(1.f/16777216.f);
    const float u1=random01(seed),u2=random01(seed);
    Bsdf b=v.bsdf;
    V wo=v.wo;
    if(lanes && !(OFF.reconnect&16)) {
        wo=lanes->wo[bits&(NW-1)];
        b.ns=laneNormal(b,lanes->nsRaw,wo);
    }
    return sampleBsdfAt(b,wo,wi,u,u1,u2);
}

// BSDF / phase value per lane with each lane's own arrival direction.
// The surface mixture also uses the rebuilt hero direction. Numerical
// ray offsets make it slightly different from the original traced one.
// The mask selects spectral values only. The surface proposal still
// picks among all directions, even when only one value is requested.
// Photon merging uses values alone and can skip unused directions.
template<bool Proposal>
SG SpecEval laneScattering(const Scatter& v,const LaneWo& L,V wi,const Wavelengths& w,unsigned mask) {
    if(OFF.reconnect&16) {     // diagnostics (biased): the hero's direction for all
        SpecEval r=evalScatterSpectral(v,wi,w);
#pragma unroll
        for(int i=0;i<NW;++i) if(!(mask&(1u<<i))) r.value.v[i]=0.f;
        return r;
    }
    SpecEval r; r.value=sp(0.f);
    if(v.medium) {
        r.pdf=Proposal?phasePdf(v,-v.wo,wi):0.f;
#pragma unroll
        for(int i=0;i<NW;++i) if(mask&(1u<<i))
            r.value.v[i]=v.bubbles?bubble::phase(-L.wo[i],wi).value(w.l[i]):
                v.aquatic?aquatic::lobes(-L.wo[i],wi).value(aquatic::fraction(v.particles,w.l[i])):
                henyeyGreenstein(-dot3(L.wo[i],wi),v.g);
        return r;
    }
    r.pdf=0.f;
#pragma unroll
    for(int i=0;i<NW;++i) {
        const bool active=mask&(1u<<i);
        if(!Proposal && !active) continue;
        Bsdf b=v.bsdf;
        b.ns=laneNormal(b,L.nsRaw,L.wo[i]);
        const BsdfParts p=evalBsdfParts(b,L.wo[i],wi);
        if(Proposal) r.pdf+=p.pdf*(1.f/NW);
        if(!active) continue;
        if(metalId(b)) {
            if(p.spec>0.f) r.value.v[i]=metalLane(b,p,conductorReturn(b,p),L.f.v[i],w.l[i]);
        } else if(p.spec>0.f || p.diff>0.f || p.film>0.f) {
            float value=dielectricLane(b,p,L.d.v[i],L.f.v[i],w.l[i]);
            if(b.layer.sheen()>0.f)
                value=pileLane(b,pileFactors(b,p),L.d.v[i],L.f.v[i],value);
            if(b.coat) value=waterFilmLane(b,p,value,w.l[i]);
            r.value.v[i]=value;
        }
        if(params.shaders.mask&graphics::WalkMask&graphics::ScatteringStages) {
            auto in=graphics::scatterInputs(b,p.nv,p.nl,p.vh);
            r.value.v[i]*=graphics::attenuation(in,w.l[i]);
        }
    }
    return r;
}
SG SpecEval evalLanes(const Scatter& v,const LaneWo& L,V wi,const Wavelengths& w,unsigned mask=0xfu) {
    return laneScattering<true>(v,L,wi,w,mask);
}
SG SP photonLaneValues(const Scatter& v,const LaneWo& L,V wi,const Wavelengths& w,unsigned mask) {
    return laneScattering<false>(v,L,wi,w,mask).value;
}

// Refracted direction of the camera ray through the surface point s, and its derivatives along the plane tangents
// e1, e2. Only reconnect ordinary Snell pairs. The hero estimator covers the two warped strips.
// s is RELATIVE to the camera (world coordinates ~1000 blocks from the origin have a float step of ~6e-5: Newton never
// reached its tolerance there and the hero's own root failed in a third of the coast's samples); cam: world position
// of the camera, for the wave phase only.
SG bool reconRefract(V cam,V face,V e1,V e2,V s,float eta,float time,V& t,V& ta,V& tb) {
    const V rel=s;
    const float Lc=sqrtf(dot3(rel,rel));
    const V in=rel*(1.f/Lc);
    const V ina=(e1-in*dot3(in,e1))*(1.f/Lc), inb=(e2-in*dot3(in,e2))*(1.f/Lc);
    V ndx,ndy,ndz;
    const V n=waveNormal<true>(face,cam+s,time,params.waves,ndx,ndy,ndz);
    if(dot3(face,n)<waveFrame::MIN_COS || !waveFrame::ordinary(-in,face,n)) return false;
    const V na=ndx*e1.x+ndy*e1.y+ndz*e1.z;
    const V nb=ndx*e2.x+ndy*e2.y+ndz*e2.z;
    const float cosI=-dot3(in,n);
    if(!(cosI>0.f)) return false;
    const float cIa=-(dot3(ina,n)+dot3(in,na)), cIb=-(dot3(inb,n)+dot3(in,nb));
    const float sinT2=eta*eta*(1.f-cosI*cosI);
    if(sinT2>=1.f) return false;
    const float cosT=sqrtf(1.f-sinT2), g=eta*cosI-cosT;
    const float cTa=eta*eta*cosI*cIa/cosT, cTb=eta*eta*cosI*cIb/cosT;
    t=in*eta+n*g;
    if(!waveFrame::ordinary(-t,face,n)) return false;
    ta=ina*eta+n*(eta*cIa-cTa)+na*g;
    tb=inb*eta+n*(eta*cIb-cTb)+nb*g;
    return true;
}

// Newton's method on the surface point s (plane through s0 spanned by e1, e2) whose refracted ray (index ratio eta)
// passes through x1. f1, f2: a fixed basis across the refracted direction (the residual's two components). x1, start
// and s relative to the camera.
SG bool reconSolve(V cam,V face,V e1,V e2,V x1,float eta,float time,V start,V& s) {
    s=start;
    const V r0=x1-start;
    const float len0=sqrtf(dot3(r0,r0));
    if(!(len0>1e-5f)) return false;
    // The residual's two components: a basis across the direction from the START point to x1 - a function of this
    // solve's own inputs. The map (wavelength, start) -> root must not depend on which lane is the hero: with a basis
    // built from the hero's refracted direction it did, and the closure argument (one verdict per family) had a gap.
    const V u0=r0*(1.f/len0);
    const V f1=unit(cross3(u0,fabsf(u0.y)<.9f?vec(0.f,1.f,0.f):vec(1.f,0.f,0.f))), f2=cross3(u0,f1);
    const float reach=.25f*len0+.05f;      // roots of the other wavelengths lie within ~1% of the depth
    int settled=0;
    for(int it=0;it<14;++it) {
        V t,ta,tb;
        if(!reconRefract(cam,face,e1,e2,s,eta,time,t,ta,tb)) return false;
        const V rel=x1-s;
        const float tau=sqrtf(dot3(rel,rel));
        if(!(tau>1e-5f)) return false;
        const V u=rel*(1.f/tau);
        const V ua=(e1-u*dot3(u,e1))*(-1.f/tau), ub=(e2-u*dot3(u,e2))*(-1.f/tau);
        const V r=t-u, ra=ta-ua, rb=tb-ub;
        const float R1=dot3(r,f1), R2=dot3(r,f2);
        const float j11=dot3(ra,f1), j12=dot3(rb,f1), j21=dot3(ra,f2), j22=dot3(rb,f2);
        const float det=j11*j22-j12*j21;
        if(!(fabsf(det)>1e-30f)) return false;
        const float da=-(j22*R1-j12*R2)/det, db=-(j11*R2-j21*R1)/det;
        s=s+e1*da+e2*db;
        const V moved=s-start;
        if(dot3(moved,moved)>reach*reach) return false;
        // converged: the step is at float resolution (relative to the distances involved); two more steps polish it
        const float tol=2e-6f*(sqrtf(dot3(s,s))+tau);
        if(da*da+db*db<tol*tol) { if(++settled>=2) return true; }
    }
    return false;
}

// Film position (pixels) of a point relative to the camera, the inverse of rayDirection; false behind the camera.
SG bool filmPoint(V eye,V rel,float& px,float& py) {
    const float* c=params.camera;
    const float z=dot3(rel,read3(c+3));
    if(!(z>1e-6f)) return false;
    const V shift=eye-read3(c);
    const bidir::PixelPos a{dot3(shift,read3(c+6)),dot3(shift,read3(c+9))};
    const auto film=bidir::projectSensor(c,rel,z,a,OFF.lens.invFocus);
    px=film.x; py=film.y;
    return true;
}

// Diagnostics counters (SPECTRALGI_RECON_STATS): 0 starts, 1 reconnected, 2 hero root, 3 other roots, 4 closure, 5 hero
// lane rejected, 6 other lanes rejected, 7 lanes invisible (reconValidate).
SG void reconStat(int i) {
    (void)i;
#ifdef __CUDACC__
    if(OFF.reconStats) atomicAdd(OFF.reconStats+i,1u);
#endif
}
// The reconnection at x1 (see the top of this file). On success: beta per lane, and in m the lanes' arrival directions,
// film points and wavelengths (accumulators cleared). false: the caller keeps the hero (collapse).
// medium: x1 is a collision in the water (volume measure), else a surface with geometric normal n1.
template<class T,class CM>
SG bool reconResolve(const T& /*tracer*/,const CM& cm,ReconMem& m,V cam,V x1,bool medium,V n1,unsigned water,
                     const Wavelengths& w,SP& beta,bool bubbleHit) {
    const ReconStart& rs=m.rs;
    const KeyLight key=keyLight();
    const float time=params.camera[C_TIME];
    const V face=rs.face;
    const V e1=unit(cross3(face,fabsf(face.y)<.9f?vec(0.f,1.f,0.f):vec(1.f,0.f,0.f))), e2=cross3(face,e1);
    const V X1=x1-cam, S0=rs.s0-cam;          // camera-relative (see reconRefract)
    const V u0=unit(X1-S0);
    // per-lane inputs in plain arrays (the loops below index them at run time; w itself must stay in registers)
    const MediumSpec air=mediumSpectral(0u,w), wat=mediumSpectral(water,w);
    float eta[NW], lam[NW], extA[NW], extW[NW], scW[NW];
#pragma unroll
    for(int k=0;k<NW;++k) {
        lam[k]=w.l[k];
        eta[k]=interfaceIndex(rs.b.from,w.l[k])/interfaceIndex(rs.b.to,w.l[k]);
        extA[k]=air.sigmaA.v[k]+air.sigmaS.v[k]; extW[k]=wat.sigmaA.v[k]+wat.sigmaS.v[k]; scW[k]=wat.sigmaS.v[k];
    }
    V s[NW];
    {
        // The hero's root (its traced point lies a ray offset off the exact path), then the family by the canonical anchor
        // closure: the anchor A is the lane of the smallest wavelength - a property of the packet, not of the hero.
        // r = N_A(hero root); s_i = N_i(r) for the other lanes; accepted iff N_A(s_i) = r for every i and the hero's rebuilt
        // root is the one it started from. Any member then reproduces r and with it the same family, so the verdict is a
        // property of the family (each path is always reconnected or always collapsed), with 2 NW - 2 solves instead of the
        // NW (NW - 1) of testing every ordered pair (7 with the hero's polish, was 13).
        if(!reconSolve(cam,face,e1,e2,X1,eta[0],time,S0,s[0])) { reconStat(2); return false; }
        int A=0;
        for(int k=1;k<NW;++k) if(lam[k]<lam[A]) A=k;
        V r=s[0];
        if(A!=0 && !reconSolve(cam,face,e1,e2,X1,eta[A],time,s[0],r)) { reconStat(3); return false; }
        const V heroRoot=s[0];
        s[A]=r;
        for(int i=0;i<NW;++i) {
            if(i==A) continue;
            V q;
            if(!reconSolve(cam,face,e1,e2,X1,eta[i],time,r,q)) { reconStat(3); return false; }
            const V rj=X1-q;
            const float tol=1e-4f*fmaxf(1.f,sqrtf(dot3(rj,rj)));
            if(i==0) {                           // the hero: its rebuilt root (N_A of it was the first solve)
                const V dq=q-heroRoot;
                if(dot3(dq,dq)>tol*tol) { reconStat(4); return false; }
                continue;
            }
            s[i]=q;
            if(OFF.reconnect&2) continue;        // diagnostics: no verification
            V back;
            if(!reconSolve(cam,face,e1,e2,X1,eta[A],time,q,back)) { reconStat(4); return false; }
            const V db=back-r;
            if(dot3(db,db)>tol*tol) { reconStat(4); return false; }
        }
    }
    // per lane: film point, Jacobians, probabilities and its own transmission
    const float* c=params.camera;
    const float K=bidir::focalProduct();
    const V fwd=read3(c+3);
    const bool airScatter=spMax(air.sigmaS)>0.f, watScatter=spMax(wat.sigmaS)>0.f;
    float dens[NW], gain[NW], fx[NW], fy[NW];
    V tk[NW];
    float Z=0.f, q0=0.f;
#pragma unroll 1
    for(int k=0;k<NW;++k) {
        dens[k]=0.f; gain[k]=0.f; tk[k]=u0; fx[k]=0.f; fy[k]=0.f;
        const V rel=s[k];
        const float Lc=sqrtf(dot3(rel,rel));
        const V dk=rel*(1.f/Lc);
        float px,py;
        if(!filmPoint(cam,rel,px,py)) { if(k==0) { reconStat(5); return false; } continue; }
        const float q=cm.filmDensity(px,py);
        if(!(q>0.f)) { if(k==0) { reconStat(5); return false; } continue; }
        if(k==0) q0=q;
        InterfaceSide side;
        const Interface f=interfaceSpectralN(dk,face,cam+s[k],rs.material,rs.b,lam[k],time,side);
        if(!side.tOk) { if(k==0) { reconStat(5); return false; } continue; }
        V t,ta,tb;
        if(!reconRefract(cam,face,e1,e2,s[k],eta[k],time,t,ta,tb)) { if(k==0) { reconStat(5); return false; } continue; }
        const V toX=X1-s[k];
        const float tau=sqrtf(dot3(toX,toX));
        const V uk=toX*(1.f/tau);
        // the solved point refracts onto x1 (the renderer's own interface, not only the derivative form above)
        { const V e=f.refracted-uk; if(dot3(e,e)>1e-8f) { if(k==0) { reconStat(5); return false; } continue; } }
        if(!medium && dot3(uk,n1)*dot3(u0,n1)<=0.f) { if(k==0) { reconStat(5); return false; } continue; }
        const float G=fabsf(dot3(cross3(e1+ta*tau,e2+tb*tau),f.refracted));
        const float cosS=fabsf(dot3(dk,face)), cosC=dot3(dk,fwd);
        if(!(G>0.f) || !(cosC>0.f)) { if(k==0) { reconStat(5); return false; } continue; }
        const float dpds=K*cosS/(Lc*Lc*cosC*cosC*cosC);
        const float D=medium?dpds/G:dpds*fabsf(dot3(f.refracted,n1))/G;
        // air: haze free flight (uniform pick: the camera's throughput is grey) and fog delta tracking
        float a,b; mediumSpan(0u,cam,dk,Lc,false,a,b);
        const float span=fmaxf(0.f,b-a), fog=expf(-fogDepth(cam,dk,0.f,Lc));
        float pAir=1.f;
        if(airScatter) { pAir=0.f; for(int i=0;i<NW;++i) pAir+=expf(-air.sigmaS.v[i]*span); pAir*=1.f/NW; }
        // Every route sees the same event type and the same endpoint.
        // At a bubble collision the endpoint density cancels out of the
        // entire ratio. Survival to that endpoint depends on the route.
        const bool waterHit=medium && !bubbleHit;
        const float cloud=bubblesActive()?expf(-mist::depth(params.waves.bubbles,cam+s[k],uk,tau)):1.f;
        float pW=0.f;
        if(waterHit) { for(int i=0;i<NW;++i) pW+=wat.sigmaS.v[i]*expf(-wat.sigmaS.v[i]*tau); pW*=1.f/NW; }
        else if(watScatter) { for(int i=0;i<NW;++i) pW+=expf(-wat.sigmaS.v[i]*tau); pW*=1.f/NW; }
        else pW=1.f;
        // A camera glint samples transmission with probability one.
        // Physical Fresnel attenuation remains in the numerator.
        const bool split=k==0?rs.split:cameraGlint(f,rs.b,key);
        dens[k]=q*D*pAir*fog*(split?1.f:1.f-f.fresnel)*pW*cloud;
        gain[k]=D*expf(-extA[k]*span)*fog*(1.f-f.fresnel)*f.eta*f.eta*expf(-extW[k]*tau)*(waterHit?scW[k]:1.f)*cloud;
        tk[k]=f.refracted; fx[k]=px; fy[k]=py;
        Z+=dens[k];
    }
    if(!(Z>0.f) || !(dens[0]>0.f)) { reconStat(5); return false; }
    if(OFF.reconStats) for(int k=1;k<NW;++k) if(!(dens[k]>0.f)) reconStat(6);
    // provisional weights: every lane assumed visible (Z over all of them); reconValidate traces the lanes' visibility
    // after the sample and rescales the accumulators to the true Z. The path carries them x the hero's film density q0
    // (~ samples per pixel there) and reconValidate divides it out: roulette and splitting then see a throughput of the
    // size of an ordinary sample's (with 1 / q0 in it, k samples per pixel had k times the roulette kills: their deep
    // parts did not average down)
    m.qHero=q0;
#pragma unroll
    for(int k=0;k<NW;++k) {
        beta.v[k]=dens[k]>0.f?float(NW)*gain[k]*q0/Z:0.f;
        m.lw.wo[k]=-tk[k];
        m.px[k]=fx[k]; m.py[k]=fy[k]; m.l[k]=lam[k];
        m.sk[k]=s[k]; m.dens[k]=dens[k];          // (roots relative to the camera)
    }
    m.x1=x1; m.medium=medium?1:0; m.Zp=Z;
    m.acc=sp(0.f);
    return true;
}

// After the sample (few values live: cheap traces): lane k > 0 has a path only if the camera sees the water at s_k and
// s_k sees x1. Lanes without one leave the MIS sum and their contributions are dropped; the rest were weighted with the
// provisional Z (every contribution after x1 is linear in its lane's throughput), so they are rescaled by Zp / Z: the
// same estimate as visibility known at x1. (Path decisions such as roulette used the provisional throughputs: any such
// probability is unbiased as long as its weight is applied, which it was.)
template<class T>
SG void reconValidate(const T& tracer,ReconMem& m,V cam) {
    float Z=m.dens[0];
    const V face=m.rs.face, x1=m.x1;
    const bool medium=m.medium!=0;
    const bool check=!(OFF.reconnect&4);      // diagnostics: no visibility (biased near occluders)
    // Fractional whitewater changes both transmission and the density
    // of a successful refracted path. Apply it once to both sides of
    // the balance heuristic, using each wavelength's actual crossing.
    if(check) {
        Z*=m.rs.clearArea;
        m.acc.v[0]*=m.rs.clearArea;
    } else Z=m.Zp;
#pragma unroll 1
    for(int k=1;k<NW;++k) {
        if(!check || !(m.dens[k]>0.f)) continue;
        const V rel=m.sk[k], toX=(x1-cam)-rel;
        const float Lc=sqrtf(dot3(rel,rel));
        const V dk=rel*(1.f/Lc);
        const V from=offsetPoint(cam+rel,face,toX*(1.f/sqrtf(dot3(toX,toX))));
        const V seg=x1-from;
        const float dist=sqrtf(dot3(seg,seg));
        bool seen=true;
        float clearArea=1.f;
#pragma unroll 1
        for(int r=0;r<2 && seen;++r) {
            const V ro=r==0?cam:from, rd=r==0?dk:seg*(1.f/dist);
            const float tmax=r==0?Lc*1.0005f+2e-3f:medium?dist:dist*1.001f+2e-3f;
            const Hit h=tracer.closest(ro,rd,tmax,true);
            if(r==0) {
                const auto ref=m.rs.entrance;
                seen=h.t>=0.f && h.instance==ref.instance && fabsf(h.t-Lc)<=1e-3f*fmaxf(1.f,Lc);
                if(seen && h.primitive!=ref.primitive) {
                    const Quad* q=params.sections[ref.instance];
                    const Quad &a=q[ref.primitive>>1],&b=q[h.primitive>>1];
                    seen=reconDomain::commonPlane(a,ref.primitive,b,h.primitive) && contactOf(a)==contactOf(b);
                }
                if(seen && sea::aerated(params.waves)) {
                    clearArea=1.f-unpack(h,ro,rd).coverage;
                    seen=clearArea>0.f;
                }
            }
            else seen=medium?h.t<0.f:(h.t>=0.f && reconDomain::same(m.endpoint,h.instance,h.primitive) &&
                                     fabsf(h.t-dist)<=2e-3f*fmaxf(1.f,dist));
        }
        if(seen) {
            Z+=m.dens[k]*clearArea;
            m.acc.v[k]*=clearArea;
        } else { m.dens[k]=0.f; m.acc.v[k]=0.f; reconStat(7); }
    }
    const float scale=m.Zp/(Z*m.qHero);       // true Z, and the hero's film density the path carried (reconResolve)
#pragma unroll
    for(int k=0;k<NW;++k) m.acc.v[k]*=scale;
#ifndef SPECTRALGI_PACKET
    // The primary measurement already added foreground light. Replacing
    // beta at x1 also discarded its deterministic camera transmission.
    // Recover it once per visible lane, outside the random-walk state.
    // No density factor: this is independent of free-flight survival.
    if(params.sky.cloud || atmosphere::finiteAir() || landscape::captured()) {
#pragma unroll 1
        for(int k=0;k<NW;++k) if(m.acc.v[k]!=0.f) {
            const V rel=m.sk[k];
            const float L=sqrtf(dot3(rel,rel));
            m.acc.v[k]*=atmosphere::laneTransmission(rel*(1.f/L),L,m.l[k]);
        }
    }
#endif
}
