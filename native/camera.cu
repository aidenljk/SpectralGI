#include "offline_device.cuh"

#include "transport/key_images.cuh"

// One thread per pixel of the current tile, samplesPerLaunch camera samples each. The pixel filter is a
// truncated Gaussian sampled by importance (filtered image estimated without bias), or a box (radius .5).
template<bool Manifold,bool Guides>
SG void cameraTile() {
    const uint3 id=optixGetLaunchIndex();
    const OfflineParams& off=*params.offline;
    const int x=off.tileX+int(id.x), y=off.tileY+int(id.y);
    if(x>=params.width || y>=params.height) return;
    const int at=y*params.width+x;
    F4 sum{},sq{},alb=off.albedo[at],nor=off.normal[at];
    if constexpr (!Guides) { sum=off.sum[at]; sq=off.sumSq[at]; }
    // Motion uses the first valid surface, or the first sky sample.
    // Save only the sample index across traces. Replay the same film and
    // pupil variates on demand, even for multiple samples per launch.
    V firstPoint=gray(0.f); int first=-1;
    const auto images=Guides?keyImages::Counts{}:keyImages::samples(x,y);
    for(int k=0;k<off.samplesPerLaunch;++k) {
        const unsigned pass=off.pass+unsigned(k);
        detector::Sampler rng(unsigned(at),off.seed,pass);
        unsigned seed=detector::pathSeed(unsigned(at),off.seed,pass,off.lens.invFocus>0.f);
        const auto offset=bidir::filterOffset(rng);
        const float fx=offset.x, fy=offset.y;
        const auto ray=bidir::primaryRay(bidir::samplePupil(rng),x+.5f+fx,y+.5f+fy);
        const Media medium={cameraMediumOf(),0u};
        OfflineAov aov{gray(0.f),gray(0.f),gray(0.f),false,gray(0.f),1.f};
        V c=offlineSample<Manifold,Guides,OptixTracer,NoPtMerge>(
            OptixTracer{},ray.origin,ray.direction,medium,seed,&aov,&rng,nullptr,images.direct!=0,images.water!=0);
        if(images.water) {
            V image=keyImages::integrate<true>(OptixTracer{},x,y,unsigned(at),pass,images.water);
#ifdef SG_AUDIT_PATH
            pathAudit::report(image,pathAudit::WaterImage,pass);
#endif
            c=c+image;
        }
        if(images.direct) {
            V image=keyImages::integrate<false>(OptixTracer{},x,y,unsigned(at),pass,images.direct);
#ifdef SG_AUDIT_PATH
            pathAudit::report(image,pathAudit::DirectImage,pass);
#endif
            c=c+image;
        }
        c=finite3(c);
        if constexpr (!Guides) {
            if(off.clampRadiance>0.f && !off.strict) {
                const float m=maximum(c);
                if(m>off.clampRadiance) c=c*(off.clampRadiance/m);
            }
            if(off.ptImage) { F4& im=off.image[at]; im.x+=c.x; im.y+=c.y; im.z+=c.z; }   // Adaptive: one sample, accumulated later
            else {
                sum.x+=c.x; sum.y+=c.y; sum.z+=c.z; sum.w+=1.f;
                sq.x+=c.x*c.x; sq.y+=c.y*c.y; sq.z+=c.z*c.z; sq.w+=1.f;
            }
        }
        if(aov.valid) {
            alb.x+=aov.albedo.x; alb.y+=aov.albedo.y; alb.z+=aov.albedo.z;
            nor.x+=aov.normal.x; nor.y+=aov.normal.y; nor.z+=aov.normal.z;
            if(first<0) { firstPoint=aov.position; first=k; }
        }
        if(off.specular) {   // (sky: no surface; Ray Reconstruction's sky guides, as the real-time pass writes them: roughness 1)
            F4& spe=off.specular[at];
            spe.x+=aov.specular.x; spe.y+=aov.specular.y; spe.z+=aov.specular.z; spe.w+=aov.valid?aov.roughness:1.f;
        }
        alb.w+=1.f; nor.w+=1.f;
    }
    if constexpr (!Guides) { off.sum[at]=sum; off.sumSq[at]=sq; }
    off.albedo[at]=alb; off.normal[at]=nor;
    // A sky sample is provisional. Keep the first positive depth across
    // launches, even when a CPU film with guides resumes at GPU pass zero.
    // The guide count is local to the pixel and independent of the PT budget.
    if(off.motion && (first>=0 || alb.w==float(off.samplesPerLaunch)) && off.motion[at].z==0.f) {
        // Cinema: where the first surface of this pixel was in the previous frame (OptiX flow input); a pixel that sees
        // the sky: where its direction was (the sky moves with the camera's rotation).
        float px=0.f, py=0.f; bool ok=false;
        const bool firstValid=first>=0;
        detector::Sampler rng(unsigned(at),off.seed,off.pass+unsigned(firstValid?first:0));
        const auto offset=bidir::filterOffset(rng);
        const float firstDx=offset.x, firstDy=offset.y;
        const float u=rng.next(), v=rng.next();
        const auto pupil=bidir::pupilPoint(off.lens,u,v);
        const auto ray=bidir::primaryRay(pupil,x+.5f+firstDx,y+.5f+firstDy);
        // The surface's virtual position: on the sample's camera ray at the surface's distance (primary surface
        // replacement, as the real-time guides): the surface itself where it is seen directly; behind water or glass the
        // AOV surface lies off the ray (refraction), and its own reprojection put that offset into the motion (the
        // pool's flow was off by tens of pixels and Ray Reconstruction rejected or smeared its history there).
        if(firstValid) firstPoint=ray.origin+ray.direction*sqrtf(dot3(firstPoint-ray.origin,firstPoint-ray.origin));
        {
            const float* c=off.prevCamera;
            const auto prev=bidir::pupilPoint(off.previousLens,u,v);
            V rel=firstValid?firstPoint-bidir::pupilOrigin(c,prev):ray.direction;
            float z=dot3(rel,read3(c+3));
            if(z>1e-4f) {
                const auto film=bidir::projectSensor(c,rel,z,prev,off.previousLens.invFocus);
                px=film.x; py=film.y;
                ok=true;
            }
        }
        // Stored relative to the pixel centre: the consumers take flow = (x + .5) - motion, which is then exactly the
        // motion of that sample's surface point (it lies up to the filter radius, 1.5 px, off the centre: the flow of a
        // 2x upscaling temporal denoiser was off by up to 3 output pixels).
        // z: view depth of that surface (distance along the camera axis, blocks; 0 = none, the sky): the depth buffer of
        // shader packs' post-processing of offline renders (ShaderPost.processImage). Like the albedo and normal AOVs it
        // is the first surface that is not a clear window or water.
        const float viewDepth=firstValid?fmaxf(0.f,dot3(firstPoint-cameraOrigin(),read3(params.camera+3))):0.f;
        off.motion[at]=F4{ok?px-firstDx:0.f,ok?py-firstDy:0.f,viewDepth,ok?1.f:0.f};
    }
}

#if !defined(SG_SPLIT) || defined(SG_CORE)
extern "C" __global__ void __raygen__offline() { cameraTile<false,false>(); }
#endif
#if !defined(SG_SPLIT) || defined(SG_MANIFOLD)
extern "C" __global__ void __raygen__manifold() { cameraTile<true,false>(); }
#endif
#if !defined(SG_SPLIT) || defined(SG_FILM)
extern "C" __global__ void __raygen__guides() { cameraTile<false,true>(); }

// Iteration image -> accumulation (one sample per pixel: camera paths + every splat of the iteration).
// Path-traced tiles of the tile-local Adaptive add their samples themselves (__raygen__tilePT); idle tiles take none.
extern "C" __global__ void __raygen__accumulate() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    F4& img=BI.image[at];
    V c=finite3(vec(img.x,img.y,img.z));
    const float probes=img.w;
    img=F4{0.f,0.f,0.f,0.f};
    const int mode=pixelMode(int(id.x),int(id.y));
    if(BI.measureOnly && BI.probeShift && candidateSlot(int(id.x),int(id.y))<0) return;
    if ((mode==1 || mode==0) && keyImages::enabled(mode==1?1:2) && probes>0.f) {
        const auto n=keyImages::decode(probes);
        // A fresh scramble per iteration. Earlier detector samples may
        // have changed the allocator. No iteration borrows an earlier
        // net's remaining strata after observing its leading points.
        const unsigned salt=hash32(0x2da8e31du^unsigned(BI.iteration));
        if(n.direct) c=c+keyImages::integrate<false>(OptixTracer{},id.x,id.y,unsigned(at),0,n.direct,salt);
        if(n.water) c=c+keyImages::integrate<true>(OptixTracer{},id.x,id.y,unsigned(at),0,n.water,salt);
        c=finite3(c);
        if(mode==0) recordPtEstimate(at,tileOfPixel(id.x,id.y),c);
    }
    if (mode!=1) return;
#ifdef SG_AUDIT_PATH
    pathAudit::estimate(at,c,0);  // k=0 identifies bidirectional tiles.
#endif
    // the non-strict radiance clamp (biased; it was applied to path-traced samples only)
    if (BI.clampRadiance>0.f && !BI.strict) { const float m=maximum(c); if (m>BI.clampRadiance) c=c*(BI.clampRadiance/m); }
    if (!BI.measureOnly) {
        F4& s=BI.sum[at]; s.x+=c.x; s.y+=c.y; s.z+=c.z; s.w+=1.f;
        F4& q=BI.sumSq[at]; q.x+=c.x*c.x; q.y+=c.y*c.y; q.z+=c.z*c.z; q.w+=1.f;
    }
    if (BI.candStats) {                             // Adaptive: moments (and largest sample) of the bidirectional samples
        const int slot=candidateSlot(int(id.x),int(id.y));
        if(slot<0) return;
        const float l=luminance(c);
        candAdd(BI.candStats+CAND_STRIDE*(size_t(candidateSlots())+size_t(slot)),c);
        if (BI.tileMoments) {
            const float span=float(adaptiveProbes::span(int(id.y),params.height,BI.probeShift));
            float* t=BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tileOfPixel(int(id.x),int(id.y)))+1);
            atomicAdd(t,span*l); atomicAdd(t+1,span);
        }
    }
}

// Medium at OFF.probe (cinema cameras on a keyframe track, see mediumAt).
extern "C" __global__ void __raygen__mediumAt() {
    if (BI.probeResult) *BI.probeResult=mediumAt(OptixTracer{},vec(BI.probe[0],BI.probe[1],BI.probe[2]));
}
#endif
