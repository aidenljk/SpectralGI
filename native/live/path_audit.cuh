#pragma once

// Present only in an explicit tools/build-device.py --audit-live build.
// Never feed the observations into sampling, clamping or display. Keep
// the launch, seed, queue order and all source PDFs unmodified. Device
// printf has a finite FIFO: use small film regions and raw readback.
namespace audit {
enum Source { Sky=1, Disc, Emitter, LampSample, KeySample, SkySample, Caustic, Glitter, Total };
struct Path {
#ifdef SG_AUDIT_LIVE
    unsigned long long chain=0;
    __device__ __forceinline__ void visit(unsigned material) { chain=(chain<<4)|(material&15u); }
    __device__ __forceinline__ void hit(Source source,V contribution,V pathWeight,int depth,float pdf,float mis) const {
        const PathStart& start=params.starts[optixGetLaunchIndex().x];
        const V initial=vec(start.weight[0],start.weight[1],start.weight[2]);
        const V c=initial*contribution;
        if(maximum(c)<float(SG_AUDIT_LIVE)) return;
        const int x=start.pixel%params.width,y=start.pixel/params.width;
#ifdef SG_AUDIT_X
        if(x<SG_AUDIT_X || y<SG_AUDIT_Y || x>=SG_AUDIT_X+SG_AUDIT_W || y>=SG_AUDIT_Y+SG_AUDIT_H) return;
#endif
        const V beta=initial*pathWeight;
        printf("SGA %d %d %d %x %d %d %llx %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g\n",
               params.frame,x,y,start.bits,int(source),depth,chain,c.x,c.y,c.z,beta.x,beta.y,beta.z,pdf,mis);
    }
#else
    __device__ __forceinline__ void visit(unsigned) {}
    __device__ __forceinline__ void hit(Source,V,V,int,float,float) const {}
#endif
};
} // namespace audit
