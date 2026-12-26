#include "../../native/live/walk_order.h"
#include <cassert>
#include <cstdio>
#include <algorithm>
#include <random>
#include <vector>

int main() {
    using namespace walkOrder;
    // The two counters may be reserved in unrelated orders. Include
    // batches where every extra request loses the capacity race.
    std::mt19937 rng(109219);
    long long launches=0;
    for (unsigned trial=0;trial<4000;++trial) {
        const unsigned pixels=1+rng()%1536;
        const unsigned budget=trial%8==0?0:rng()%(5*pixels+1);
        const unsigned cap=pixels+budget;
        std::vector<unsigned> n(pixels),order,seen(cap);
        std::vector<Slots> slots(pixels);
        unsigned requested=0,first=0,second=0,total=0;
        for (unsigned i=0;i<pixels;i++) {
            if (!(rng()&7)) continue;
            unsigned extra=rng()%6;
            requested+=extra;
            if (requested>budget || !(rng()&15)) extra=0;
            n[i]=1+extra;
            slots[i].main=rng()%n[i];
            slots[i].base=first++;
            total+=n[i];
            order.push_back(i);
        }
        std::shuffle(order.begin(),order.end(),rng);
        for (unsigned i:order) {
            slots[i].last=cap-second-1;
            second+=n[i]-1;
            for (unsigned j=0;j<n[i];j++) {
                unsigned k=slots[i].at(j);
                assert(k<cap && seen[k]++==0);
            }
        }
        assert(first+second==total && total<=cap);
        for (unsigned i=0;i<cap;i++) assert(bool(seen[i])==occupied(i,cap,first,second));
        launches+=total;
    }
    std::printf("RGB placement: %lld starts in 4000 independent schedules\n",launches);
}
