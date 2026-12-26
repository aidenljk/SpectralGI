#pragma once
#include "optics.cuh"

// Histogram helpers (shared by the GPU passes and the CPU photo path): bin of a log2 luminance, a bin's level, and the
// robust mean of the 45..97th percentile (counts may be centre-weighted). Highlight
// protection integrates a second, smaller log-luminance interval. A single percentile
// jumped several stops when the projected area of a lamp crossed 1% of the frame.
SG int exposureBin(float ev) {
    const int b=int((ev-EXPOSURE_EV_MIN)*(EXPOSURE_BINS/EXPOSURE_EV_SPAN));
    return b<0?0:(b>EXPOSURE_BINS-1?EXPOSURE_BINS-1:b);
}
SG float exposureLevel(int i) { return EXPOSURE_EV_MIN+(i+.5f)*(EXPOSURE_EV_SPAN/EXPOSURE_BINS); }
SG bool exposureMean(const unsigned* bins,float& average,float& bright) {
    float total=0.f;
    for(int i=0;i<EXPOSURE_BINS;++i) total+=float(bins[i]);
    if(total<1.f) return false;
    const float lo=.45f*total,hi=.97f*total,tail=.875f*total,top=.995f*total;
    float acc=0.f,sum=0.f,weight=0.f;
    float highlights=0.f;
    for(int i=0;i<EXPOSURE_BINS;++i) {
        const float c=float(bins[i]), a=fmaxf(acc,lo), b=fminf(acc+c,hi), level=exposureLevel(i);
        if(b>a) { sum+=level*(b-a); weight+=b-a; }
        highlights+=level*fmaxf(0.f,fminf(acc+c,top)-fmaxf(acc,tail));
        acc+=c;
    }
    if(weight<=0.f) return false;
    average=sum/weight;
    bright=highlights/(top-tail);
    return true;
}
SG float meterTarget(float average,float bright,float compensation,float middle) {
    // Limit the range of the meter itself. A deliberate compensation
    // must still work when the meter reaches the dark-scene ceiling.
    const float key=clampf(log2f(middle)-.70f*average,-4.f,7.f);
    return fminf(12.f,compensation+fminf(key,log2f(3.f)-bright));
}
// One thread finishes the previous frame, consumes the histogram and moves the
// exposure state towards the target. Empty frames retain the previous adaptation.
constexpr float METER_STEP_MS=1000.f/60.f;
SG void updateMeter(unsigned* bins,float* state,float compensation,float middle,float elapsedMs=METER_STEP_MS) {
    if(!bins || !state) return;
    if(bins[EXPOSURE_BINS+1]) state[2]=float(bins[EXPOSURE_BINS])/float(bins[EXPOSURE_BINS+1]);
    float average,bright;
    const bool ok=exposureMean(bins,average,bright);
    for(int i=0;i<EXPOSURE_SLOTS;++i) bins[i]=0u;
    if(!ok) return;
    const float target=meterTarget(average,bright,compensation,middle);
    float now=state[0]>0.f?log2f(state[0]):target;
    if(!(now==now) || now>12.f) now=target;
    // A first-order eye response in stops. Retain the tuned 60 Hz
    // constants without changing speed when the frame rate changes.
    // A long pause or a shader compile does not simulate minutes of vision.
    const float decay=target>now?.965f:.93f;
    const float steps=clampf(elapsedMs,1.f,200.f)/METER_STEP_MS;
    now+=(target-now)*(1.f-powf(decay,steps));
    state[0]=exp2f(now);
    state[1]=exp2f(average);
}
