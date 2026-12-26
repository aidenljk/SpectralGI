#pragma once
// Called in namespace bidir with the bidirectional path and branch state in scope.
// At a sampled-only GGX boundary we cannot connect an independently
// chosen direction. Do carry the reverse/forward density ratio across it:
// the two reciprocal microsurface walks have the same geometric masking,
// Fresnel factors and tail survival. Only projected area and eta remain.
// hitUpdate already divided dVC and dVM by the incident cosine.
template<class S> bool leaveSampled(State& st,const Hitinfo& hi,unsigned sd,S& rng) {
    const auto step=sampleSpectralBoundary(st.d,hi.sf,hi.b,laneWavelength(st.w,st.band),sd,st.light);
    if(!(step.weight>0.f)) return false;
    // The cap has only delta choices. As in leaveSpecular below,
    // all intermediate cosine ratios cancel.
    const float ratio=paneWater(hi.sf)?fabsf(dot3(step.dir,hi.sf.ng)):
                      fmaxf(fabsf(dot3(st.d,hi.sf.ng)),1.e-6f)*step.eta2;
    st.dVCM=0.f; st.dVC*=ratio; st.dVM*=ratio;
    st.beta=st.beta*(step.weight*(st.light?1.f:step.eta2));
    if(step.transmitted) st.media=hi.b.next;
    st.o=interfaceOrigin(hi.sf,step.dir); st.d=step.dir;
    ++st.len;
    return deepRoulette(st,rng);
}

template<class S,class Split> bool sampledEvent(State& st,const Hitinfo& hi,S& rng,Split& split,unsigned extra,
                                             bool disperse,bool spread) {
    const unsigned sd=rng.seed();
    if(disperse) {
        if(spread) {
            const int go=min(NW-1,int(rng.next()*NW));
            const unsigned crn=rngSave(rng);
            #pragma unroll
            for(int i=1;i<NW;++i) {
                State b=st;
                b.band=i+1; b.fresh=i==go?2:1; b.beta=bandOnly(st.beta,i);
                if(!spZero(b.beta) && leaveSampled(b,hi,sd,rng)) split.push(b,extra,crn);
            }
            if(OFF.waveCrn) rngRestore(rng,crn);
            st.band=1; st.beta=bandOnly(st.beta,0); st.fresh=go==0?2:1;
        } else terminateSecondary(st.w);
    }
    return leaveSampled(st,hi,sd,rng);
}

// Leaves a specular vertex along newDir (normal used: the interface's solved normal, for the importance adjoint).
template<class S> bool leaveSpecular(State& st,const Hitinfo& hi,V newDir,S& rng) {
    // Importance carries the ratio of the projected Jacobians. In
    // the interior this is the usual shading-normal adjoint. Camera
    // radiance is unchanged. All photon and VCM walks go through here.
    if(st.light && !hi.film && hi.side.water) {
        const V g=sideFace(st.d,hi.sf.ng),n=hi.side.ns;
        st.beta=st.beta*waveFrame::adjoint(st.d,newDir,g,n);
    }
    const float c=fabsf(dot3(hi.sf.ng,newDir));
    st.dVCM=0.f; st.dVC*=c; st.dVM*=c;
    st.o=interfaceOrigin(hi.sf,newDir); st.d=newDir;
    ++st.len;
    return deepRoulette(st,rng);
}
// A reflected view of the solar disc can be tens of thousands of times
// brighter than the transmitted view. Raising the chance of reflection
// here does not require an extra dispersive branch slot. Change measure
// on the entire packet first. The usual per-lane Fresnel corrections
// below still refer to the original, common strategy probabilities.
SG bool discCoin(SP& beta,float u,float proposal,float floor) {
    if(!(proposal>0.f && proposal<floor)) return u<proposal;
    const bool reflect=u<floor;
    beta=beta*(reflect?proposal/floor:(1.f-proposal)/(1.f-floor));
    return reflect;
}
// Specular event: reflection or refraction (a shared coin on packets, each wavelength on its own branch otherwise,
// and a dispersive refraction of the whole packet splits it into single-wavelength branches, see offline.cuh
// bandOnly). extra: the caller's loop flags, stored with each new branch.
// One additional camera continuation at a *primary* delta boundary.
// Trace transmission first. Its wavelength stack is again empty before
// returning to this whole packet. In particular a transmitted, collapsed
// hero must never supply the PDF for the four reflected wavelengths.
struct DiscReturn {
    V o,d;
    SP beta;
    unsigned seed;
    bool active=false;

    template<class S> bool pop(State& st,const Wavelengths& cameraPacket,S& rng) {
        if(!active) return false;
        active=false;
        // After the first delta there is no connectable vertex on the
        // camera side. All three reverse MIS recurrences are zero.
        st=State{};
        st.o=o; st.d=d; st.beta=beta; st.w=cameraPacket;
        st.len=2; st.finite=true; st.specular=true; st.look=true;
        rngRestore(rng,seed);
        return true;
    }
};

template<class S,class Split> bool specularEvent(State& st,const Hitinfo& hi,S& rng,Split& split,unsigned extra=0u,
                                                const KeyLight* primary=nullptr,DiscReturn* second=nullptr) {
    V newDir;
    if (hi.film) newDir=st.d-hi.sf.ng*(2.f*dot3(st.d,hi.sf.ng));
    else {
        const Interface& f=hi.f;
        const bool disp=dispersiveBoundary(hi.sf,hi.b) && !(OFF.dispDiag&(st.light?2:1));
        const bool packet=st.band==0 && !singleWavelength(st.w);
        const bool enterHero=OFF.waveSplit==1 && !st.light && st.specular && hi.b.next.current;
        const bool spread=disp && packet && !enterHero && Split::enabled && OFF.waveSplit &&
            (!st.light || OFF.waveSplit==2 || (OFF.reconnect && !(OFF.reconnect&8)) ||
             sameMedium(hi.b.next.current,cameraMediumOf()));
        if(sampledBoundary(hi.sf)) return sampledEvent(st,hi,rng,split,extra,disp && packet,spread);
        const float proposal=spread?splitReflection(st.d,hi.sf.ng,hi.b,hi.side,f,st.w):f.fresnel;
        const float floor=primary && OFF.discProposal>0.f && cameraGlint(f,hi.b,*primary)?OFF.discProposal:0.f;
        const bool both=floor==1.f && second && !st.media.current && !st.media.outer && proposal>0.f && proposal<1.f;
        if(both) {
            second->o=interfaceOrigin(hi.sf,f.reflected);
            second->d=f.reflected;
            second->beta=st.beta*f.fresnel;
            if(disp && packet)
                #pragma unroll
                for(int i=1;i<NW;++i) {
                    bool ok;
                    const auto fi=interfaceOnNormal(st.d,hi.sf.ng,hi.b,st.w.l[i],hi.side,ok);
                    second->beta.v[i]=st.beta.v[i]*fi.fresnel;
                }
            second->seed=rng.seed();
            second->active=true;
            // Cancel the transmission branch's former selection density.
            // Its per-lane corrections and eta factors still apply below.
            st.beta=st.beta*(1.f-proposal);
        }
        if (!both && discCoin(st.beta,rng.next(),proposal,floor==1.f?0.f:floor)) {
            if (spread) st.beta.v[0]*=f.fresnel/proposal;
            if (disp && packet)
                #pragma unroll
                for (int i=1;i<NW;++i) {
                    bool ok;
                    const Interface fi=interfaceOnNormal(st.d,hi.sf.ng,hi.b,st.w.l[i],hi.side,ok);
                    st.beta.v[i]*=fi.fresnel/proposal;
                }
            newDir=f.reflected;
        } else {
            if (!hi.side.tOk && !spread) return false;
            V outDir=f.refracted; float outEta=f.eta;
            if (disp && packet) {
                if (enterHero) {
                    // camera paths ENTERING a medium before any scattering vertex: the hero wavelength alone, x NW (as
                    // offlineSample: splitting there multiplied the whole path, merges included, by four); the pdf form,
                    // as the light paths' collapse, so two collapsed ends compensate once (combined)
                    terminateSecondary(st.w);
                } else if (spread) {
                    // (with the reconnection, camera paths keep all four wavelengths behind the water too: photons there
                    // split as well, so a merge is not single-wavelength from the light side)
                    // (light paths split only into the camera's own medium: a camera path meets photons in another medium
                    // through a dispersive interface too, collapsed to the hero (above), so only their hero lane would be
                    // used - the other three were light-pass cost for nothing: pool from above, relMSE x1.4)
                    // every branch is evaluated at its next scattering vertex (stored photon, light sampling, merging), then one
                    // of them, chosen here uniformly, goes on x NW (offline.cuh): the dispersed light keeps all wavelengths
                    // where it lands, the rest of the path costs what one path costs
                    const int go=min(NW-1,int(rng.next()*NW));
                    const unsigned crn=rngSave(rng);           // every branch continues from here (common random numbers)
                    #pragma unroll
                    for (int i=1;i<NW;++i) {
                        bool ok;
                        const Interface fi=interfaceOnNormal(st.d,hi.sf.ng,hi.b,st.w.l[i],hi.side,ok);
                        if (!ok) continue;                      // total internal reflection for this wavelength
                        State b=st;
                        b.band=i+1; b.media=hi.b.next; b.fresh=i==go?2:1;
                        b.beta=bandOnly(st.beta,i)*((1.f-fi.fresnel)/(1.f-proposal)*(st.light?1.f:fi.eta*fi.eta));
                        if (!spZero(b.beta) && leaveSpecular(b,hi,fi.refracted,rng)) split.push(b,extra,crn);
                    }
                    if (OFF.waveCrn) rngRestore(rng,crn);       // (a deep roulette above must not move the shared state)
                    if (!hi.side.tOk) return false; // queued siblings can still transmit
                    st.band=1;
                    st.beta=bandOnly(st.beta,0)*((1.f-f.fresnel)/(1.f-proposal));
                    st.fresh=go==0?2:1;
                } else terminateSecondary(st.w);
            }
            newDir=outDir; st.media=hi.b.next;
            if (!st.light) st.beta=st.beta*(outEta*outEta);  // radiance across the interface; importance unscaled
        }
    }
    return leaveSpecular(st,hi,newDir,rng);
}
