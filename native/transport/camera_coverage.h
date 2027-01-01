#pragma once

// A pinhole survey at a fixed angular grid. The camera and light estimators
// have the same transport settings. This only decides whether to pay for
// bidirectional calibration. No beauty samples or variances enter the test.
namespace cameraCoverage {
constexpr unsigned char other=0, leaf=1, open=2, glass=3, emitter=4;

#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
struct Survey {
    int count=0, leaves=0, sky=0, clear=0, lights=0;
    void read(const unsigned char* visible,int n) {
        for(int i=0;i<n;++i) {
            ++count;
            leaves+=visible[i]==leaf;
            sky+=visible[i]==open;
            clear+=visible[i]==glass;
            lights+=visible[i]==emitter;
        }
    }
    float fraction() const { return count?float(leaves)/count:0.f; }

    // Require labelled foliage, a daylight opening, very little primary
    // glass/ice and few direct emitters. Keep ponds under the independent
    // water switch. A flower, banner or fence is not a leaf.
    bool canopy(float wet) const {
        return count>0 && wet>=0.f && wet<.02f && 10*leaves>=count && 200*sky>=count
            && 50*clear<count && 100*lights<=count;
    }
};
#endif
} // namespace cameraCoverage
