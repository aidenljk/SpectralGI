#pragma once
// Continue through a solid or a liquid. A microsurface walk is a
// sampled-only vertex: no independent light connection is made there.
// Crossing it also invalidates the smooth water manifold proposal.
SG bool sampledCameraLane(PathState& s,const Surface& sf,Boundary b,float lambda,unsigned sampleSeed,float u) {
    const auto step=sampleSpectralBoundary(s.d,sf,b,lambda,sampleSeed,false,u);
    if(!(step.weight>0.f)) return false;
    s.beta=s.beta*(step.weight*step.eta2);
    // A water cap is a chain of specular vertices. Its projected
    // cosine ratios telescope. GGX instead cancels the area ratio
    // with the reverse/forward density, leaving only eta squared.
    if(s.flags&PATH_MCAM) {
        if(paneWater(sf)) {
            const float c=fabsf(dot3(s.d,sf.ng));
            s.vcDVC*=c>1.e-6f?fabsf(dot3(step.dir,sf.ng))/c:0.f;
        } else s.vcDVC*=step.eta2;
    }
    s.flags=(s.flags|PATH_BENT)&~(PATH_MNEE|PATH_REFRACT1);
    if(step.transmitted) s.media=b.next;
    s.d=step.dir;
    return true;
}

SG bool sampledCamera(PathState& s,const Surface& sf,Boundary b,bool disperse,bool spread,bool primary,
                    int trailN,PendingPaths& pending,unsigned& seed,float u) {
    const unsigned sd=hash32(seed+=0x9e3779b9u);
    if(disperse) {
#ifndef SPECTRALGI_PACKET
        // Independent photo branches have their own origin and medium:
        // two neighbouring wavelengths may leave on opposite sides.
        if(spread) {
            const bool all=primary && OFF.cameraSplit>=2;
            const int go=min(NW-1,int(random01(seed)*NW));
            #pragma unroll
            for(int i=1;i<NW;++i) {
                PathState t=s;
                t.band=i+1; t.trailMark=trailN; t.fresh=all?0:i==go?2:1; t.crn=seed;
                t.beta=bandOnly(s.beta,i);
                if(spZero(t.beta) || !sampledCameraLane(t,sf,b,s.w.l[i],sd,u)) continue;
                t.o=interfaceOrigin(sf,t.d);
                pending.pushLane(t,i);
            }
            s.band=1; s.beta=bandOnly(s.beta,0); s.fresh=all?0:go==0?2:1;
        } else
#endif
        // Compact live sibling slots share the outgoing medium. The
        // hero estimator supports a change of medium at any wavelength.
        terminateSecondary(s.w);
    }
    return sampledCameraLane(s,sf,b,laneWavelength(s.w,s.band),sd,u);
}

template<bool AllowManifold,class CM>
SG bool cameraDielectric(PathState& s,const Surface& sf,bool front,const KeyLight& key,int events,
                         bool reconOn,const CM* cm,int trailN,PendingPaths& pending,unsigned& seed,float& windowCoin,float u=-1.f) {
    Boundary b=boundary(s.media,sf.material,front,sf.contact);
    const bool disp=dispersiveBoundary(sf,b) && !(OFF.dispDiag&1) &&
                    !((OFF.dispDiag&4) && !(s.depth==0 && !(s.flags&PATH_BENT) && b.next.current && !s.media.current)) &&
                    !((OFF.dispDiag&8) && s.depth==0);
    const bool packet=s.band==0 && !singleWavelength(s.w);     // four wavelengths still together
    const bool enterHero=OFF.waveSplit==1 && s.depth==0 && b.next.current;
    const bool spread=disp && packet && !enterHero && OFF.waveSplit && pending.top+NW-1<=OFFLINE_STACK;
    const bool primary=events==0 && !s.depth && !(s.flags&PATH_BENT);
    if(sampledBoundary(sf))
        return sampledCamera(s,sf,b,disp && packet,spread,primary,trailN,pending,seed,u);
    // Fresnel per wavelength for the reflection weights; the hero (or the branch's own wavelength)
    // decides; the normal is chosen reciprocally (interfaceSpectralN).
    InterfaceSide side;
    Interface f=interfaceSpectralN(s.d,sf.ng,sf.point,sf.material,b,laneWavelength(s.w,s.band),params.camera[C_TIME],side,sf.displaced);
    // VCM dVC through a specular vertex (caustic MIS of PT tiles): x |cos out| / |cos in| (geometric
    // normal), for reflection AND refraction - with wave normals a reflection changes the angle too
    auto dvc=[&](PathState& t,V out) {
        if(!(t.flags&PATH_MCAM)) return;
        const float cin=fabsf(dot3(sf.ng,s.d)), cout=fabsf(dot3(sf.ng,out));
        t.vcDVC*=cin>1e-6f?cout/cin:0.f;
    };
    float proposal=spread?splitReflection(s.d,sf.ng,b,side,f,s.w):f.fresnel;
    // A specular view of the sky can be orders of magnitude brighter than
    // the bottom of a pool. Integrate both water or glass choices instead
    // of reconstructing the missing one from neighbouring pixels. Keep
    // enough stack space for all refracted wavelengths, including at TIR.
    bool branch=OFF.cameraSplit && primary;
#ifndef SPECTRALGI_PACKET
    if(cm && primary && cameraGlint(f,b,key)) branch=true;
    if(!cm && OFF.waterGuide>=4 && possibleGlint(f,b,sf,key,s.depth,events)) branch=true;
    // A plane-parallel pane can show an emitter displaced by two
    // internal reflections. Roulette picks this image with probability
    // roughly F². Only the original camera chain is eligible. At a full
    // stack retain the usual probability instead of losing a branch.
    const bool returning=s.flags&PATH_WINDOW_RETURN;
    const bool window=!cm && OFF.windowGuide && !s.depth && !spread &&
        (s.flags&PATH_BENT) && !(s.flags&PATH_WINDOW_END) && kind(b.from)==1 && !b.to &&
        proposal>0.f && proposal<1.f;
    const bool fork=window && (OFF.windowGuide==2 || OFF.windowGuide==4 ||
                               (OFF.windowGuide==3 && returning));
    if(fork) branch=true;
#endif
    const bool both=branch && proposal>0.f && proposal<1.f && pending.top+(spread?NW:1)<=OFFLINE_STACK;
#ifdef SPECTRALGI_PACKET
    // The main reflection slot may still hold the front of the pane.
    // A scalar wavelength (or an undispersed packet) needs only one
    // additional pair. No queue index or wavelength PDF is changed.
    if(!both && !s.depth && !s.fresh && s.flags==(PATH_CAMERA|PATH_SPECULAR|PATH_BENT) &&
       !s.media.current && !s.media.outer && !b.from && waterImage(sf,s.d) &&
       // A one-lane launch still owns its original detector density.
       // Only a collapsed multi-lane hero would lose its rescaled PDF.
       (s.band || (!disp && !singleWavelength(s.w))) && pending.pool.tag==0 &&
       params.offline->cameraSplit>=2 && proposal>0.f && proposal<1.f) {
        pending.pool.save(s,sf,f);
        s.beta=s.beta*(1.f-f.fresnel);
        proposal=0.f;
    }
#endif
    if(both) {
        PathState r=s;
        r.flags=(r.flags|PATH_BENT)&~(PATH_MNEE|PATH_REFRACT1);
#ifndef SPECTRALGI_PACKET
        if(window) {
            r.flags|=returning?PATH_WINDOW_END:PATH_WINDOW_RETURN;
            s.flags|=PATH_WINDOW_END;
        }
#endif
        r.beta=s.beta*f.fresnel;
        if(disp && packet) {
            #pragma unroll
            for(int i=1;i<NW;++i) {
                bool ok;
                r.beta.v[i]=s.beta.v[i]*interfaceOnNormal(s.d,sf.ng,b,s.w.l[i],side,ok).fresnel;
            }
        }
        dvc(r,f.reflected);
        r.d=f.reflected;
        r.o=interfaceOrigin(sf,r.d);
        r.trailMark=trailN;
        if(reconOn && primary) r.flags|=PATH_GLINT;
        pending.push(r);
        // The spread loop below already applies (1-Fi)/(1-proposal).
        if(!spread) s.beta=s.beta*(1.f-f.fresnel);
        proposal=0.f;
    }
    const float independent=random01(seed);
    float draw=u>=0.f?u:independent;
    float q=proposal;
#ifndef SPECTRALGI_PACKET
    if(window && !fork && !both) {
        q=fmaxf(.20f,proposal);
        if(OFF.windowGuide>=5) {
            // Spend a contiguous interval of the scrambled axis on the
            // displaced image. Conditional on the first reflection, u/q
            // is uniform. Reusing it here stratifies both outcomes with
            // one coordinate and does not grow the branch stack.
            const float first=OFF.windowGuide==5?.0625f:OFF.windowGuide==6?.125f:
                              OFF.windowGuide==7?.1875f:OFF.windowGuide==8?.25f:.125f;
            const float second=OFF.windowGuide==7?2.f/3.f:.5f;
            q=fmaxf(returning?second:first,proposal);
            if(returning && windowCoin>=0.f) draw=windowCoin;
            if(!returning && draw<q && OFF.windowGuide!=9)
                windowCoin=fminf(draw/q,.99999994f);
        }
        s.beta=s.beta*(draw<q?proposal/q:(1.f-proposal)/(1.f-q));
        s.flags|=draw<q && !returning?PATH_WINDOW_RETURN:PATH_WINDOW_END;
    }
#endif
#ifdef SPECTRALGI_PACKET
    (void)windowCoin;
    // At a later scattering vertex the wavelength queue cannot branch again.
    // Change just the probability of following the shared reflection.
    // Restore the original proposal before its per-wavelength factors.
    if(s.depth && !b.from && kind(sf.material)==3 && key.sun && OFF.waterGuide &&
       !(params.flags&NO_NEE) && inKeyCone(key,f.reflected)) {
        q=shore::reflectionChance(proposal,true);
        s.beta=s.beta*shore::branchWeight(proposal,q,draw<q);
    }
#endif
    if(draw<q) {
        if(spread) s.beta.v[0]*=f.fresnel/proposal;
        if(disp && packet)
            #pragma unroll
            for(int i=1;i<NW;++i) {
                bool ok;
                const Interface fi=interfaceOnNormal(s.d,sf.ng,b,s.w.l[i],side,ok);
                s.beta.v[i]*=fi.fresnel/proposal;
            }
        dvc(s,f.reflected);
        s.d=f.reflected;
        s.flags&=~(PATH_MNEE|PATH_REFRACT1);   // a reflection: not a manifold path
    } else {
        if(!side.tOk && !spread) return false;
        const bool refract1=AllowManifold && (s.flags&PATH_MNEE) && !(s.flags&PATH_REFRACT1) &&
            kind(sf.material)==3 && kind(b.from)==3 && !b.to && !sf.contact && !sf.displaced &&
            waterSun::horizontal(sf.ng) && waterSun::sameLevel(s.mnee.level,sf.point.y);
        V outDir=f.refracted; float outEta=f.eta;
        if(disp && packet) {
            if(enterHero) {
                // The camera's first chain ENTERING a medium (a pool seen from above, a window): the hero
                // wavelength alone, x NW. Splitting here made every pixel behind the surface four full
                // paths - each merging against the photon map - and cost more than its colour noise (equal
                // time, pool from above: relMSE x1.6); a random wavelength instead of the hero lost the
                // iterations' golden-ratio stratification of the hero (x1.3). The hero's photons are the
                // lane-1 chain of the split light paths. Light paths, the way out of a medium (sky and sun
                // glints seen from under water) and deeper vertices keep splitting. (The collapse is the
                // pdf form, terminateSecondary, as for light paths, so a merge or connection of two
                // collapsed ends compensates once - bidir::combined.)
                // With the reconnection (recon.cuh) the camera's first hit, water seen from air, keeps
                // all four wavelengths up to its next scattering vertex, where the other wavelengths are
                // reconnected to the hero's vertex (or the path collapses there after all). The segment
                // in between runs with a grey throughput: its free flight samples the uniform four-lane
                // mixture, the same for every hero choice.
                if(reconOn && events==0 && !s.media.current && kind(sf.material)==3 && !(s.flags&PATH_BENT)) {
                    ReconStart& rs=cm->mem->rs; rs.s0=sf.point; rs.face=sideFace(s.d,sf.ng); rs.material=sf.material; rs.b=b;
                    rs.entrance={sf.instance,2u*sf.quad+sf.upperTriangle};
                    rs.heroIn=s.beta.v[0]*outEta*outEta;
                    rs.clearArea=1.f-sf.coverage;
                    rs.split=both;
                    s.beta=sp(1.f/(outEta*outEta));     // x eta^2 below: grey 1
                    s.flags|=PATH_RECON;
                } else terminateSecondary(s.w);
            } else if(spread) {
                const bool all=primary && OFF.cameraSplit>=2;
                const int go=min(NW-1,int(random01(seed)*NW));   // the branch that goes on after its next vertex
                // wavelength splitting: the other wavelengths continue as branches of their own
                #pragma unroll
                for(int i=1;i<NW;++i) {
                    bool ok;
                    const Interface fi=interfaceOnNormal(s.d,sf.ng,b,s.w.l[i],side,ok);
                    if(!ok) continue;                  // total internal reflection for this wavelength
                    PathState t=s;
                    t.band=i+1; t.trailMark=trailN; t.fresh=all?0:i==go?2:1; t.crn=seed;
                    t.beta=bandOnly(s.beta,i)*((1.f-fi.fresnel)/(1.f-proposal)*fi.eta*fi.eta);
                    dvc(t,fi.refracted);
                    t.d=fi.refracted; t.media=b.next;
                    if(refract1) t.flags|=PATH_REFRACT1; else t.flags&=~(PATH_MNEE|PATH_REFRACT1);
                    t.flags|=PATH_BENT;
                    t.o=interfaceOrigin(sf,t.d);
                    if(!spZero(t.beta)) pending.pushLane(t,i);
                }
                if(!side.tOk) return false; // the other lanes are already queued
                s.band=1;
                s.beta=bandOnly(s.beta,0)*((1.f-f.fresnel)/(1.f-proposal));
                s.fresh=all?0:go==0?2:1;
            } else terminateSecondary(s.w);
        }
        dvc(s,outDir);
        s.d=outDir; s.media=b.next;
        s.beta=s.beta*(outEta*outEta);       // radiance across the interface
        if(refract1) s.flags|=PATH_REFRACT1;
        else s.flags&=~(PATH_MNEE|PATH_REFRACT1);
    }
    s.flags|=PATH_BENT;
    return true;
}
