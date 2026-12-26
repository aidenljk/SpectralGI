#pragma once

// The hardware hit includes the original cutout result. Both walks reuse
// it, including the instance mask and range used by the primary ray.
SG void startRay(PathStart& q,int at,Hit h,V origin,V dir,Media medium) {
    q.origin[0]=origin.x; q.origin[1]=origin.y; q.origin[2]=origin.z;
    q.dir[0]=dir.x; q.dir[1]=dir.y; q.dir[2]=dir.z;
    q.media[0]=medium.current; q.media[1]=medium.outer;
    q.hit[0]=__float_as_uint(h.t); q.hit[1]=h.primitive; q.hit[2]=h.instance; q.hit[3]=h.uv;
    q.pixel=unsigned(at);
}

#include "window_water.cuh"

struct CameraGuide { float scale; V tint; };

SG CameraGuide enqueueCamera(int at,Hit h,const Surface& first,V eye,V dir,Media medium,
                             bool cameraScatters,unsigned seed) {
#ifdef SG_PRIMARY
    // One slot per camera ray. The spectral continuation owns all
    // reflection and wavelength branches, including their random streams.
    PathStart& q=params.starts[atomicAdd(params.startCount,1u)];
    startRay(q,at,h,eye,dir,medium);
    return {1.f,gray(1.f)};
#else
    using cameraStarts::Start;
    Hit next{};
    int cached=-1;
    float guideOffset=0.f;
    const bool reference=params.flags&REFERENCE,hitSomething=h.t>=0.f;
    int maxScatter=reference?(1<<20):max(1,min(12,params.bounces));
    Start starts[6];
    int count=0;
    // Resolve froth as an extra start on the water interface. Glass frame texels take the
    // stochastic path. A scattering camera medium (under water, haze) is split too: both branches
    // start at the interface and carry the transmittance of the first segment, and one more start
    // (scatterOnly) follows the camera ray only if it scatters before the interface. A coin flip
    // between reflection and refraction here made the whole view through the surface noise.
    // Reference mode takes the stochastic interface instead: its band is fixed at this first
    // dielectric event and kept for the whole path (no green-only first refraction).
    const float froth=hitSomething && kind(first.material)==3?first.coverage:0.f;
    const bool glassy=hitSomething && dielectric(first.material) && first.coverage<=froth && !sampledBoundary(first) &&
                      !reference && !(params.flags&SPECTRAL_WALK);
    float virtualScale=1.f, slabDepth=0.f;
    V guideTint=gray(1.f);
    Boundary b{};
    if(!glassy) starts[count++]={eye,dir,gray(1.f),medium,-1,START_SKYNEE|START_TRACED|START_DEMOD};
    else {
        bool front=dot3(dir,first.ng)<0.f;
        b=boundary(medium,first.material,front,first.contact);
        Interface green=interfaceAt(dir,first.ng,first.point,first.material,b,1,params.camera[C_TIME],params.waves,first.displaced);
        const V through=cameraScatters?liveFog::shadow(medium.current,eye,dir,h.t,true):segmentBeer(b.from,h.t);
        // Denoiser guides follow the stronger branch: the mirror image above 50% reflectance (grazing
        // views, total internal reflection), otherwise what is seen through the interface. Through a
        // single water surface the image of a point at distance d behind it appears at about d*ni/nt.
        const bool mirror=green.fresnel>.5f;
        opticalRay(at,first,h.t,mirror,mirror?green.reflected:green.refracted);
        if(kind(first.material)==3 && !mirror) virtualScale=green.eta;
        // Split bands only where glass acts as a prism. A parallel slab (panes, walls of
        // glass blocks) re-collimates every band, and water's dn ~ .006 is invisible.
        // Total reflection is decided per band: just past green's critical angle (glass to air,
        // 41.19 to 41.33 degrees) red still transmits about 30%, so green must not veto the split.
        bool split=(params.flags&DISPERSION) && !waterIndexKind(first.material) && (green.fresnel<1.f ||
            interfaceAt(dir,first.ng,first.point,first.material,b,0,params.camera[C_TIME],params.waves,first.displaced).fresnel<1.f ||
            interfaceAt(dir,first.ng,first.point,first.material,b,2,params.camera[C_TIME],params.waves,first.displaced).fresnel<1.f);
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
        // The probe only makes sense behind an entry face. Seen from inside glass the first interface
        // is already the exit: its bands leave in different directions whatever lies beyond.
        // A parallel surface met inside the glass that is not its exit (a wall the block rests on)
        // also ends the split: there the bands land within 0.4% of the glass thickness of each other.
        if(!waterIndexKind(first.material) && green.fresnel<1.f && front) {
            V inside=offsetPoint(first.point,first.ng,green.refracted);
            Hit exit=trace(inside,green.refracted,8.f,OPTIX_RAY_FLAG_NONE,VIS_PRIMARY|VIS_LOOK);
            if(exit.t>0.f) {
                Surface back=unpack(exit,inside,green.refracted);
                if(fabsf(dot3(back.ng,first.ng))>.9999f && !sampledBoundary(back)) {
                    split=false;
                    Boundary bo=boundary(b.next,back.material,dot3(green.refracted,back.ng)<0.f,back.contact);
                    if(front && dielectric(back.material) && back.coverage<=0.f &&
                       bo.to==medium.current && bo.next.current==medium.current && !bo.next.outer) {
                        Interface out=interfaceAt(green.refracted,back.ng,back.point,back.material,bo,1,params.camera[C_TIME],params.waves,back.displaced);
                        if(out.fresnel<1.f) {
                            V a=segmentBeer(b.next.current,exit.t);
                            float f1=green.fresnel,f2=out.fresnel, scale=green.eta*green.eta*out.eta*out.eta;
                            V d=gray(1.f)-a*a*(f1*f2);
                            slabT=vec(a.x/d.x,a.y/d.y,a.z/d.z)*((1.f-f1)*(1.f-f2)*scale);
                            slabR=gray(f1)+vec(a.x*a.x/d.x,a.y*a.y/d.y,a.z*a.z/d.z)*((1.f-f1)*(1.f-f1)*f2);
                            slabOrigin=offsetPoint(back.point,back.ng,out.refracted);
                            slabDir=out.refracted; slabMedia=bo.next;
                            slabDepth=cameraDistance::apparent(exit.t,green.eta,mirror);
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
            bands[k]=interfaceAt(dir,first.ng,first.point,first.material,b,k,params.camera[C_TIME],params.waves,first.displaced);
            if(k==0) fresnel.x=bands[k].fresnel; else fresnel.z=bands[k].fresnel;
        }
        const bool glitter=cameraStarts::highlight(first,dir,green,front,medium,through,starts,count,seed);
        starts[count++]={interfaceOrigin(first,green.reflected),green.reflected,fresnel*through,
                         {b.from,medium.outer},reference?-1:1,
                         (mirror?START_GUIDE:0u)|START_SKYNEE|(glitter?START_NOSUN:0u)|START_REFLECT};
        // A prism refracts each band differently: all three bands are traced (each on its own channel),
        // so the colour is exact every frame. A single random band with weight 3 put pure-colour noise
        // into the 1-sample reconstruction input (neon speckles on glass edges).
        guideTint=through*(mirror?fresnel:slab?slabT:gray(1.f-green.fresnel));
        if(slab) cameraStarts::throughPane(at,slabOrigin,slabDir,slabT*through,slabMedia,h.t+slabDepth,mirror,
                                          starts,count,seed,next,cached,virtualScale,guideTint,guideOffset);
        else for(int k=split?0:1;k<=(split?2:1);++k) if(bands[k].fresnel<1.f)
            starts[count++]={interfaceOrigin(first,bands[k].refracted),bands[k].refracted,
                             (split?vec(k==0?1.f:0.f,k==1?1.f:0.f,k==2?1.f:0.f):gray(1.f))*through*((1.f-bands[k].fresnel)*bands[k].eta*bands[k].eta),
                             b.next,split?k:(reference?-1:1),(!mirror && (!split || k==1)?START_GUIDE:0u)|START_SKYNEE};
        if(cameraScatters) {
            // Blue has the largest haze cross section. Keep a floor even
            // when a very short segment rounds to unit transmission.
            const float q=!medium.current?clampf(4.f*(1.f-through.z),1.f/64.f,1.f):.25f;
            if(q>0.f && random01(seed)<q)
                starts[count++]={eye,dir,gray(1.f/q),medium,-1,START_SKYNEE|START_TRACED|START_SCATTERONLY};
        }
        if(froth>0.f) {
            // Partition every start (including the in-scattering companion).
            // The new path runs full free flight and chooses the covered lobe
            // only if it reaches this surface. Water never splits RGB bands:
            // reflection, refraction, glitter, medium and foam fit in five.
            for(int j=0;j<count;++j) {
                starts[j].weight=starts[j].weight*(1.f-froth);
                if(froth>=.5f) starts[j].flags&=~START_GUIDE;
            }
            starts[count++]={eye,dir,gray(froth),medium,-1,START_SKYNEE|START_TRACED|START_FROTH};
        }
    }
    // The drop moves independently of the view refracted through it.
    // Keep its own depth, normal and ballistic flow at the first surface.
    if(hitSomething && first.material==LIQUID_DROP)
        for(int j=0;j<count;++j) starts[j].flags&=~START_GUIDE;
    // Neural radiance cache: ~1/24 of the pixels trace full training paths each frame (a different
    // subset every frame); the rest stop at their second vertex once the cache is warm.
    int nrc=0;
    const bool nrcWarm=params.nrcReady && params.nrcValid && *params.nrcValid>=200000u;
    if((params.flags&NRC) && !reference && params.nrcParams && maxScatter>=3)
        nrc=hash32(unsigned(at)*9781u^unsigned(params.frame)*6271u)%24u==0u?1:nrcWarm?2:0;
    // Distance tier: a primary hit beyond tierDistance (16-block stochastic transition, no ring) gets the far tier's
    // bounce cap (walkPass). Its sun / sky / lamp light at the first vertices stays exact; deeper bounces are cut.
    const bool farTier=!reference && params.tierDistance>0.f && hitSomething &&
                       h.t>params.tierDistance+16.f*(random01(seed)-.5f);
    // Reserve one start per pixel before spending the extra slots. A sudden
    // cut to a screenful of dispersive glass can exceed the previous frame's
    // budget. Sample one branch with compensation instead of dropping pixels.
    if(count>1) {
        const unsigned extras=unsigned(count-1);
        const unsigned budget=params.startCapacity-unsigned(params.width*params.height);
        if(atomicAdd(params.startCount+1,extras)+extras>budget) {
            float sum=0.f,chosen=0.f;
            int keep=0;
            for(int j=0;j<count;++j) {
                const float weight=fmaxf(1.e-6f,maximum(starts[j].weight));
                sum+=weight;
                if(!j || random01(seed)*sum<weight) { keep=j; chosen=weight; }
            }
            cached=keep==cached?0:-1;
            starts[0]=starts[keep];
            starts[0].weight=starts[0].weight*(sum/chosen);
            count=1;
        }
    }
    // The first counter compacts one primary per participating pixel.
    // Count secondary writes separately from attempted reservations.
    // Local branch numbers stay intact, including the seed and the guide.
    const bool grouped=params.startOrder && count>1;
    walkOrder::Slots slots{atomicAdd(params.startCount,grouped?1u:unsigned(count)),0u,0u};
    if(grouped) {
        slots.last=params.startCapacity-1u-atomicAdd(params.startCount+2,unsigned(count-1));
        for(int i=1;i<count;++i) if(starts[i].flags&START_GUIDE) slots.main=unsigned(i);
    }
    for(int j=0;j<count;++j) {
        const unsigned atQueue=grouped?slots.at(unsigned(j)):slots.base+j;
        if(atQueue>=params.startCapacity) break;
        const Start& s=starts[j];
        PathStart q;
        startRay(q,at,j==cached?next:h,s.origin,s.dir,s.media);
        // For a fresh ray pass the full offset in the unused t field.
        // A cached opaque hit needs that field, so carry its glass
        // length beside the branch instead. The physical first hit
        // remains unchanged for foreground fog and cloud compositing.
        const bool cachedGuide=(s.flags&(START_TRACED|START_GUIDE))==(START_TRACED|START_GUIDE);
        if(!(s.flags&START_TRACED)) q.hit[0]=__float_as_uint(guideOffset+slabDepth/virtualScale);
        q.weight[0]=s.weight.x; q.weight[1]=s.weight.y; q.weight[2]=s.weight.z;
        const int mode=(s.flags&START_DEMOD)?(nrc==1?(nrcWarm?3:1):nrc):(nrc==1?1:0);
        q.bits=unsigned(s.band+1)|(s.flags|(farTier?START_FAR:0u))<<2|unsigned(mode)<<12|
               cameraDistance::pack(unsigned(j),cachedGuide?slabDepth:0.f);
        params.starts[atQueue]=q;
    }
    return {virtualScale,guideTint};
#endif
}
