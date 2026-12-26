#pragma once

// The interactive walk never recursively splits a diffuse bounce. Only the
// camera's first event can defer a whole reflected packet. Transmission can
// then defer three individual wavelengths. LIFO finishes them before
// the reflection can use these slots again.
#if defined(SPECTRALGI_PACKET) && !defined(SG_TRANSMIT)
// A pane can put a second, high-contrast interface in the camera chain.
// Keep *one* air-side reflection per lane, independent of the dispersion
// stack and its queue. At depth zero, before a diffuse/phase event, the
// incoming MIS and medium state are known. Never clone a full PathState.
// 0: available, >0: transmission in progress, -1: tracing the reflection.
struct PoolReflection {
    V origin,dir;
    SP weight;
    int tag;

    __device__ __forceinline__ void save(const PathState& s,const Surface& sf,const Interface& f) {
        origin=interfaceOrigin(sf,f.reflected);
        dir=f.reflected;
        weight=s.beta*f.fresnel;
        tag=s.band+1;
    }
    __device__ __forceinline__ PathState resume(const Wavelengths& camera) {
        PathState s{};
        s.w=camera; s.prevCount=1.f; s.prevCell=-1;
        s.o=s.prevPos=origin; s.d=dir; s.beta=weight;
        s.flags=PATH_CAMERA|PATH_SPECULAR|PATH_BENT;
        s.band=tag-1;
        tag=-1;
        return s;
    }
};
#endif
#ifdef SG_TRANSMIT
// Keep exactly one scalar path live across traversal and SER. A suspended
// air-side reflection belongs to this lane of the same queue entry. It is
// consumed after transmission, from exactly the RNG left by that walk.
constexpr int OFFLINE_STACK=1;
constexpr bool SORT_SPECTRAL_HITS=true;
struct PendingPaths {
    struct Pool {
        int tag;
        __device__ __forceinline__ void save(const PathState& s,const Surface& sf,const Interface& f) {
            const unsigned index=optixGetLaunchIndex().x;
            auto& out=params.offline->transmission.packets[index/4].pool[index%4];
            const V o=interfaceOrigin(sf,f.reflected);
            out={{o.x,o.y,o.z},{f.reflected.x,f.reflected.y,f.reflected.z},s.beta.v[0]*f.fresnel};
            tag=1;
        }
    } pool;
    PathState first;
    int top;
    __device__ __forceinline__ void begin(PathState s) {
        const unsigned index=optixGetLaunchIndex().x;
        const auto& queue=params.offline->transmission;
        const auto& p=queue.packets[index/4];
        const bool reflected=queue.phase==TransmissionQueue::Pool;
        pool.tag=reflected?-1:0;
        s.beta=sp(reflected?p.pool[index%4].weight:p.lane[index%4].w);
        s.flags=reflected?PATH_CAMERA|PATH_SPECULAR|PATH_BENT:__float_as_uint(p.origin.w);
        s.band=1;
        first=s;
        top=1;
    }
    __device__ __forceinline__ PathState pop() { top=0; return first; }
    __device__ __forceinline__ void push(const PathState&) {}
    __device__ __forceinline__ void pushLane(const PathState&,int) {}
};
#elif defined(SPECTRALGI_PACKET)
constexpr int OFFLINE_STACK=NW;
constexpr bool SORT_SPECTRAL_HITS=true;
static_assert(NW==4,"The lane selector assumes a four-wavelength packet");

struct PendingPaths {
    PoolReflection pool;
    Wavelengths packet;
    V origin[NW-1];
    Media medium;
    float4 lane[NW-1];
    int depth,top;
    unsigned mask,flags,fresh,seed;

    // The primary ray is still in its unique camera queue slot. Read the
    // primary hit before reusing the slot. Only pixel is live after the walk.
    __device__ __forceinline__ void begin(const PathState& first) {
        packet=first.w;
        top=1;
        fresh=0;
        mask=params.offline->transmission.phase==TransmissionQueue::Reflect?1u:0u;
    }
    __device__ __forceinline__ void push(const PathState& s) {
        PathStart& q=params.starts[optixGetLaunchIndex().x];
        q.origin[0]=s.o.x; q.origin[1]=s.o.y; q.origin[2]=s.o.z;
        q.dir[0]=s.d.x; q.dir[1]=s.d.y; q.dir[2]=s.d.z;
        for(int i=0;i<NW;++i) q.hit[i]=__float_as_uint(s.beta.v[i]);
        q.media[0]=s.media.current; q.media[1]=s.media.outer;
        q.bits=s.flags;
        mask|=1u;
        ++top;
    }
    __device__ __forceinline__ void pushLane(const PathState& s,int i) {
        // Siblings have the same transmitted geometric half-space, medium,
        // depth, flags and random state. A drop clips the offset against
        // its contracted facets along each refracted direction separately.
        mask|=1u<<i;
        origin[i-1]=s.o; medium=s.media; depth=s.depth; flags=s.flags; seed=s.crn;
        fresh=(fresh&~(3u<<(2*i)))|(unsigned(s.fresh)<<(2*i));
        lane[i-1]=make_float4(s.d.x,s.d.y,s.d.z,s.beta.v[i]);
        ++top;
    }
    // Only a complete smooth split (one saved reflection and four
    // transmissions) with common random numbers can leave the stack.
    // Always count eligible work. A full queue still traces every path
    // inline, with exactly the same estimator and no extra roulette.
    __device__ __forceinline__ bool submit(const PathState& s,unsigned rng) {
        const auto& queue=params.offline->transmission;
        if(queue.phase!=TransmissionQueue::Split || s.band!=1 || mask!=15u || s.fresh || s.depth || !rng) return false;
        const unsigned at=atomicAdd(params.startCount+1,1u);
        if(at>=queue.capacity) return false;
        auto& p=queue.packets[at];
        p.origin=four(s.o,__uint_as_float(s.flags));
        p.start=optixGetLaunchIndex().x;
        p.medium=medium.current; p.outer=medium.outer; p.seed=rng;
        p.lane[0]=four(s.d,s.beta.v[0]);
        // The original LIFO order is 0, 3, 2, 1, reflection.
        for(int i=1;i<4;++i) {
            const float4 f=lane[3-i];
            p.lane[i]={f.x,f.y,f.z,f.w};
        }
        top=0;
        return true;
    }
    __device__ __forceinline__ PathState pop() {
        --top;
        PathState s{};
        s.w=packet; s.prevCount=1.f; s.prevCell=-1;
        if(mask&~1u) {
            // Some wavelengths may be totally reflected. Use the highest
            // occupied bit to preserve their exact order and random stream.
            const int i=31-__clz(mask);
            const float4 f=i==1?lane[0]:i==2?lane[1]:lane[2];
            mask^=1u<<i;
            s.o=i==1?origin[0]:i==2?origin[1]:origin[2]; s.d=vec(f.x,f.y,f.z); s.media=medium;
            s.flags=flags; s.depth=depth; s.band=i+1; s.fresh=(fresh>>(2*i))&3; s.crn=seed;
            s.beta=bandOnly(sp(f.w),i);
        } else {
            const auto& queue=params.offline->transmission;
            const unsigned task=optixGetLaunchIndex().x;
            const unsigned index=queue.phase==TransmissionQueue::Reflect?queue.packets[task].start:task;
            const PathStart& q=params.starts[index];
            s.o=read3(q.origin); s.d=read3(q.dir); s.media={q.media[0],q.media[1]};
            s.flags=mask?q.bits:PATH_CAMERA|PATH_SPECULAR;
            for(int i=0;i<NW;++i) s.beta.v[i]=mask?__uint_as_float(q.hit[i]):1.f;
            mask=0;
        }
        s.prevPos=s.o;
        return s;
    }
};
#else
constexpr int OFFLINE_STACK=6;
constexpr bool SORT_SPECTRAL_HITS=false;

#if defined(SG_SPLIT) && defined(SG_CORE)
// Independent GPU camera walks, including branched PT. Descendants
// inherit the same wavelength packet. The only change they can make
// is to retire secondary wavelengths and scale the hero PDF once.
// The guide trail, vertex merging and manifold data belong to other
// programs. Retain every MIS field, ordering and all six stack slots.
struct PendingPaths {
    static_assert(NW == 4 && PATH_WINDOW_END < 65536u, "Update branch packing");
    static constexpr unsigned HERO_ONLY = 0x80000000u;
    struct Entry {
        V o, d;
        SP beta;
        Media media;
        V prev;
        float pdf, count;
        int cell, depth;
        unsigned flags;
        float travel;
        unsigned crn;
#ifdef SG_AUDIT_PATH
        PathState::History audit;
#endif
    };
    Wavelengths packet;
    Entry stack[OFFLINE_STACK];
    int top;

    void begin(const PathState& s) { packet=s.w; top=0; push(s); }

    void push(const PathState& s) {
        // Bits 0..15 flags, 16..17 roulette after a split, 24..26 lane, 31 hero.
        const unsigned f=s.flags | (singleWavelength(s.w)?HERO_ONLY:0u)
             | (unsigned(s.band)<<24) | (unsigned(s.fresh)<<16);
        stack[top++]={s.o,s.d,s.beta,s.media,s.prevPos,s.prevPdf,s.prevCount,
                      s.prevCell,s.depth,f,s.travel,s.crn};
#ifdef SG_AUDIT_PATH
        stack[top-1].audit=s.audit;
#endif
    }
    void pushLane(const PathState& s,int) { push(s); }

    PathState pop() {
        const auto e=stack[--top];
        PathState s{};
        s.o=e.o; s.d=e.d; s.beta=e.beta; s.media=e.media;
        s.prevPos=e.prev; s.prevPdf=e.pdf; s.prevCount=e.count;
        s.prevCell=e.cell; s.depth=e.depth; s.flags=e.flags&65535u; s.travel=e.travel;
        s.band=(e.flags>>24)&7; s.fresh=(e.flags>>16)&3; s.crn=e.crn;
#ifdef SG_AUDIT_PATH
        s.audit=e.audit;
#endif
        s.w=packet;
        if(e.flags&HERO_ONLY) terminateSecondary(s.w);
        return s;
    }
};
#else
// Manifold, merging, monolithic and CPU walks keep the complete state.
struct PendingPaths {
    PathState stack[OFFLINE_STACK];
    int top;
    void begin(const PathState& first) { stack[0]=first; top=1; }
    void push(const PathState& s) { stack[top++]=s; }
    void pushLane(const PathState& s,int) { push(s); }
    PathState pop() { return stack[--top]; }
};
#endif
#endif
