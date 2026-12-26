// Exercise the actual independent GPU camera stack on the host.
#define SG_SPLIT
#define SG_CORE
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
#include <ctime>
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/offline.cuh"
#include <cassert>
#include <cstdio>

static bool same(V a,V b) { return a.x==b.x && a.y==b.y && a.z==b.z; }

static void match(const PathState& a,const PathState& b) {
    assert(same(a.o,b.o) && same(a.d,b.d) && same(a.prevPos,b.prevPos));
    assert(a.media.current==b.media.current && a.media.outer==b.media.outer);
    assert(a.flags==b.flags && a.band==b.band && a.fresh==b.fresh && a.crn==b.crn);
    assert(a.prevPdf==b.prevPdf && a.prevCount==b.prevCount && a.prevCell==b.prevCell);
    assert(a.depth==b.depth && a.travel==b.travel);
    for(int i=0;i<NW;++i) {
        assert(a.beta.v[i]==b.beta.v[i]);
        assert(a.w.l[i]==b.w.l[i] && a.w.pdf[i]==b.w.pdf[i]);
    }
}

int main() {
    PendingPaths paths;
    static_assert(sizeof(paths)<sizeof(PathState)*OFFLINE_STACK);
    PathState reference[OFFLINE_STACK]{};
    for(unsigned k=0;k<4096;++k) {
        PathState camera{};
        camera.w=balancedPacket((k+.5f)/4096.f);
        camera.flags=PATH_CAMERA|PATH_SPECULAR;
        camera.prevCell=-1;
        paths.begin(camera);
        match(camera,paths.pop());
        for(int i=0;i<OFFLINE_STACK;++i) {
            auto& p=reference[i];
            p=camera;
            p.o=vec(i+.1f,i+2.f,-i); p.d=vec(-2.f,i-.3f,.5f*i);
            p.prevPos=gray(-1.f-i); p.prevPdf=.01f*i; p.prevCount=.5f*i; p.prevCell=i-1;
            p.media={0x43d5ee03u+unsigned(i),0xfdec1234u-unsigned(i)};
            p.flags=(i&1)?k|PATH_GLINT:k;
            p.band=(k+i)%(NW+1); p.fresh=(k+i)%3; p.crn=k*0x9e3779b9u+i;
            p.depth=11*i; p.travel=1.e4f*i;
            for(int j=0;j<NW;++j) p.beta.v[j]=.25f*(i*NW+j);
            if(!p.band && (k&8)) terminateSecondary(p.w);
            if(p.band) paths.pushLane(p,p.band-1);
            else paths.push(p);
        }
        for(int i=OFFLINE_STACK;i;--i) {
            assert(paths.top==i);
            match(reference[i-1],paths.pop());
        }
        assert(paths.top==0);
    }
    std::printf("PASS independent path stack %zu bytes, full %zu\n",
                sizeof(paths),sizeof(reference)+sizeof(int));
}
