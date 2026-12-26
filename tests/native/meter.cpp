// Isolated adaptation math, including the previous threshold discontinuity.
#include "../../native/meter.cuh"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
// Step from a fixed initial gain toward a steady scene for half a
// second. Exposure is measured in stops for both adaptation directions.
static float step(float start,int hz) {
    unsigned bins[EXPOSURE_SLOTS]{};
    float state[EXPOSURE_STATE_FLOATS]{};
    state[0]=start;
    for(int i=0;i<hz/2;++i) {
        bins[exposureBin(-6.f)]=1;
        updateMeter(bins,state,0,.25f,1000.f/hz);
    }
    return std::log2(state[0]);
}

// Keep lamps, true black and signed channels. Sweep the whole lifted
// interval (including both shoulders), legacy profiles and twilight.
static bool nightResponse() {
    float c[CAMERA_FLOATS]{};
    c[C_SUN+1]=-1.f;
    if(nightFoot(c)!=0.f) return false;
    for(unsigned flags:{STELLAR_SKY,LUNAR_PROFILE,STELLAR_SKY|LUNAR_PROFILE}) {
        c[C_FEATURES]=float(flags);
        c[C_SUN]=0;
        if(nightFoot(c)!=1.f) return false;
        c[C_SUN]=1;
        float previous=0;
        for(int i=0;i<=15;i++) {
            c[C_SUN+1]=.01f*(2-i);
            const float next=nightFoot(c);
            if(!(next>=previous && next<=1.f) || (i<=2 && next!=0.f)) return false;
            previous=next;
        }
        c[C_SUN+1]=-1.f;
    }
    float minSlope=1.f;
    for(float strength:{0.f,.35f,.7f,1.f}) for(float toe:{0.f,.3f,.6f,1.f})
    for(float exposure:{0.f,1.f,16.f,35.f,128.f}) {
        float prev=0.f;
        for(int i=0;i<=36864;i++) {
            const float y=i/65536.f;
            const V dim=lookNight(gray(y),strength,toe,exposure);
            const float mapped=luminance(dim);
            if(!i && mapped!=0.f) return false;
            if(i) minSlope=std::min(minSlope,65536.f*(mapped-prev));
            const float end=exposure>0.f?.5f:LOOK_DIM_HI;
            if(!std::isfinite(mapped) || ((y>=end || strength==0.f) && dim.x!=y)) return false;
            prev=mapped;
        }
    }
    // A dark outdoor capture under a storm has scene-linear display
    // values near .001 .. .009 after applying the metered gain.
    auto storm=[](float y,float exposure) { return luminance(lookNight(gray(y),.7f,1.f,exposure)); };
    const float low=.001f,mid=.0024f,hi=.009f;
    const float legacy=storm(hi,0.f)-storm(low,0.f);
    const float contrast=storm(hi,128.f)-storm(low,128.f);
    std::printf("Night linear contrast %.7f -> %.7f\n",legacy,contrast);
    if(!(contrast>1.8f*legacy && storm(low,128.f)>.01f &&
         std::abs(storm(mid,128.f)-storm(mid,0.f))<.002f)) return false;
    const V signedColor=vec(-.005f,.003f,.002f);
    std::printf("Night profile minimum slope %.6f, gain at 0.0005 %.3f\n",minSlope,
        2000.f*luminance(lookNight(gray(.0005f),.7f,1.f)));
    return minSlope>.25f && lookNight(signedColor,.5f,1.f).x<0.f &&
           lookNight(gray(.0005f),.7f,1.f).y>.006f;
}

int main() {
    if(!nightResponse()) return 11;
    float last=0.f, largest=0.f;
    unsigned bins[EXPOSURE_SLOTS]{};
    float state[3]{};
    for(int bright=0;bright<=10000;++bright) {
        bins[exposureBin(-11.f)]=10000-bright;
        bins[exposureBin(0.f)]=bright;
        float average,tail;
        if(!exposureMean(bins,average,tail)) return 1;
        float value=meterTarget(average,tail,0.f,.25f);
        if(bright) {
            if(value>last+.0001f || !std::isfinite(value)) return 2;
            largest=std::max(largest,std::abs(value-last));
        }
        last=value;
        if((bright==200 && value<4.f) || (bright==2500 && value>1.75f)) return 3;
    }
    if(largest>.03f) return 4;
    bins[EXPOSURE_BINS]=18; bins[EXPOSURE_BINS+1]=3;
    updateMeter(bins,state,0.f,.25f);
    for(auto count:bins) if(count) return 5;
    if(!(state[0]>0.f && state[1]>0.f && state[2]==6.f)) return 6;
    const float before=state[0];
    updateMeter(bins,state,1.f,.25f);
    if(state[0]!=before) return 7;
    bins[exposureBin(-12.f)]=1;
    updateMeter(bins,state,0.f,.25f);
    if(!(state[0]>before && state[0]<before*1.4f)) return 8;
    for(float average:{-22.f,-9.f,-3.f,5.f}) {
        const float base=meterTarget(average,average+1,0,.25f);
        for(int ev=-8;ev<=8;++ev) {
            const float target=meterTarget(average,average+1,float(ev),.25f);
            if(std::abs(target-std::min(12.f,base+ev))>1.e-6f) return 9;
        }
    }
    for(float start:{.25f,128.f}) {
        const float ref=step(start,60);
        for(int hz:{10,24,30,48,90,144,240,360})
            if(std::abs(step(start,hz)-ref)>.00015f) return 10;
        std::printf("Half second from %.2fx at 60/240 Hz: %.6f %.6f EV\n",start,ref,step(start,240));
    }
    std::printf("PASS exposure sweep 10,001 histograms, max step %.6f EV per 0.01%%\n",largest);
}
