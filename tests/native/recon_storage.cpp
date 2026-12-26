// Fail each step of the GPU scratch preparation without exhausting the
// test machine's VRAM. The next film may be smaller than the failed one.
#include "../../native/recon_storage.h"
#include <cassert>
#include <cstdio>

struct Pool {
    std::size_t live{}, limit{};
    int calls{}, fail{};
    void step() { if(++calls==fail) throw calls; }
};
struct Buffer {
    Pool& pool;
    std::size_t bytes{}, zeroed{};
    std::size_t size() const { return bytes; }
    void clear() { pool.live-=bytes; bytes=zeroed=0; }
    void reserve(Pool& p,std::size_t n) {
        assert(&p==&pool);
        if(bytes>=n) return;
        p.step();
        assert(!bytes && p.live+n<=p.limit);
        p.live+=n;
        bytes=n;
    }
};
int main() {
    for(int fault=1;fault<=4;++fault) {
        Pool pool{0,3*64};
        Buffer splats{pool},own{pool};
        auto start=[&](std::size_t bytes,bool first) {
            sgi::prepareReconStorage(pool,splats,own,bytes,first,[&](Buffer& b,std::size_t n) {
                pool.step();
                assert(n<=b.size());
                b.zeroed=n;
            });
        };
        start(32,true);
        assert(pool.live==96);
        pool.calls=0;
        pool.fail=fault;
        try { start(64,true); assert(false); }
        catch(int stage) { assert(stage==fault); }
        assert(!pool.live && !splats.size() && !own.size());
        pool.fail=0;
        start(48,true);
        assert(splats.zeroed==96 && own.zeroed==48);
        const int calls=pool.calls;
        start(48,false);
        assert(pool.calls==calls);
        start(24,true);
        assert(pool.calls==calls+2 && splats.zeroed==48 && own.zeroed==24);
        // A large splat allocation alone cannot establish that the
        // matching local-estimate buffer is present.
        own.clear();
        start(48,false);
        assert(splats.zeroed==96 && own.zeroed==48);
    }
    std::puts("reconnection storage: four interrupted preparations, resize, reuse and repair passed");
}
