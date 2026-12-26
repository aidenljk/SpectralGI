#include "../../native/recon_pilot.h"
#include <cassert>
#include <cstdio>
#include <limits>

static ReconPilot trial(double cost,double plain=1.) {
    ReconPilot p;
    int order[2]{};
    for(int i=0;i<40;i++) if(ReconPilot::active(i,.1)) {
        bool c=ReconPilot::connect(i);
        order[c]+=i;
        p.record(c,(i==5 || i==19)?100.:(c?cost:plain));
    }
    assert(order[0]==order[1]);
    assert(p.count[0]==8 && p.count[1]==8);
    return p;
}
int main() {
    for(int i=0;i<32;i++) {
        if(i>=4 && i<=5) {
            assert(ReconPilot::active(i,-1.) && ReconPilot::connect(i));
            continue;
        }
        assert(!ReconPilot::active(i,-1.) && !ReconPilot::active(i,.004));
        assert(!ReconPilot::active(i,.25) && !ReconPilot::active(i,1.));
    }
    assert(ReconPilot::active(6,.005) && ReconPilot::active(19,.249));
    auto water=trial(1.25);
    assert(water.decide(4.,2.)==1);
    assert(water.cost[0]==1. && water.cost[1]==1.25);
    assert(water.decide(1.,100.)==1);
    assert(trial(1.4).decide(3.,2.4)==1);
    assert(trial(1.4).decide(1.42,1.)==1);
    assert(trial(1.18).decide(1.03,1.)==0);
    assert(trial(1.08).decide(1.01,1.)==1);
    assert(trial(.95).decide(1.,1.06)==1);
    assert(trial(1.).decide(0.,0.)==-1);
    assert(trial(1.).decide(std::numeric_limits<double>::quiet_NaN(),1.)==-1);
    ReconPilot missing;
    missing.record(false,0.);
    assert(missing.decide(1.,1.)==-1);
    for(int i=0;i<40;++i) {
        assert(ReconPilot::preview(i,.005)==(i==6));
        assert(!ReconPilot::preview(i,-1.) && !ReconPilot::preview(i,.004));
        assert(!ReconPilot::preview(i,.25) && !ReconPilot::preview(i,1.));
    }
    auto equal=[](int,int){return 1.;};
    auto mixed=[](int t,int arm) { return arm?(t==0?.1:1.3):1.; };
    auto strong=[](int,int arm) { return arm?.72:1.; };
    auto invalid=[](int t,int arm) { return t==3 && arm?-1.:1.; };
    auto nan=[](int,int) { return std::numeric_limits<double>::quiet_NaN(); };
    ReconPilot paired;
    assert(paired.paired(1,1.,1.2,equal)==-1);
    assert(paired.paired(4,1.,1.2,invalid)==-1);
    assert(paired.paired(4,1.,1.2,nan)==-1);
    assert(paired.paired(4,0.,1.2,equal)==-1);
    assert(paired.paired(4,1.,1.2,equal)==0);
    assert(paired.paired(4,1.,1.2,strong)==0); // irreversible for this job
    assert(ReconPilot{}.paired(4,1.,1.2,mixed)==1);
    assert(ReconPilot{}.paired(4,1.,1.2,strong)==1);
    assert(ReconPilot{}.paired(4,1.,1.05,equal)==1);
    assert(ReconPilot{}.paired(4,1.,1.20,equal)==0);
    std::puts("PASS camera reconnection crossover and matched pilot decisions");
}
