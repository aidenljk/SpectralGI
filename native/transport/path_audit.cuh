#pragma once
// Optional OptiX camera diagnostic. Each line records one term of the
// signed sensor estimate, before display, denoising or firefly control.
// Collect small crops only. Device printf is bounded. No random draws,
// ray queries, material changes or estimator decisions are made here.
namespace pathAudit {
enum Source { Escape, Disc, Emission, Manifold, KeySample, SkySample, LampSample, WaterImage, DirectImage,
              Beam, SurfaceMerge, PhotonConnection, VolumeMerge, LightTrace, EquiAngular };
#ifdef SG_AUDIT_PATH
// One record after the lane splats, visibility checks and reconstruction.
// This separates a large camera term from a large *film* contribution,
// including contributions from neighbouring camera paths and BPT tiles.
SG void estimate(int at,V c,int k) {
    if(!OFF.tileMode || OFF.measureOnly || fmaxf(maximum(c),maximum(-c))<float(SG_AUDIT_PATH)) return;
    printf("SGI %d %d %u %d %.7g %.7g %.7g\n",at%params.width,params.height-1-at/params.width,
           unsigned(OFF.iteration),k,c.x,c.y,c.z);
}
SG void report(V c,int source,unsigned pass,const PathState* path=nullptr,
               float wavelength=0.f,float pdf=0.f,float mis=1.f) {
    if(fmaxf(maximum(c),maximum(-c))<float(SG_AUDIT_PATH)) return;
    const uint3 launch=optixGetLaunchIndex();
    int x=int(launch.x)+OFF.tileX, y=int(launch.y)+OFF.tileY;
#if defined(SG_ADAPTIVE) || defined(SG_RECONNECT) || defined(SG_CAMERA_TILES)
    if(OFF.measureOnly) return;
    const int tile=int(OFF.tileList[launch.z]);
    const auto shape=optixGetLaunchDimensions();
    // Adaptive launches cover square tiles. A batched reconnection
    // launch stacks several independent samples along the Y dimension.
    const int side=int(shape.x);
    x=int(launch.x)+(tile%OFF.tilesX)*side;
    y=int(launch.y)%side+(tile/OFF.tilesX)*side;
    pass=unsigned(OFF.iteration);
#endif
    const V p=path?path->prevPos:gray(0.f);
    const auto h=path?path->audit:PathState::History{};
    printf("SGP %d %d %u %d %d %x %llx %.7g %.7g %.7g %.7g %.7g %.7g"
           " %.7g %.7g %.7g %.7g %.7g %.7g %.5g %.6g %.5g %.5g %.5g %x %u %d\n",
           x,params.height-1-y,pass,
           source,path?path->depth:0,path?path->flags:0u,h.chain,c.x,c.y,c.z,wavelength,pdf,mis,
           p.x,p.y,p.z,h.direction.x,h.direction.y,h.direction.z,h.mixture,h.proposal,h.factor,
           h.spread,h.distance,h.image,h.beam,path?path->band:0);
}
#endif
} // namespace pathAudit
