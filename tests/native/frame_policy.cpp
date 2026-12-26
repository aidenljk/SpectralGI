#include "../../native/live/frame_policy.h"
#include <cassert>
#include <cstdio>

using namespace sgi::live;

int main() {
    const int rgb=Indirect|Cache|DirectReuse|IndirectReuse|Photons|Denoise;
    const int balanced=SPECTRAL_WALK|SPECTRAL_BALANCED;
    const int fast=SPECTRAL_WALK|SPECTRAL_FAST;
    assert(canonicalFlags(rgb|SPECTRAL_BALANCED,0)==rgb);
    assert(canonicalFlags(rgb|balanced,0)==(Indirect|Denoise|balanced));
    assert(canonicalFlags(rgb,1u<<graphics::Illuminant)==(Indirect|Denoise|SPECTRAL_WALK));
    assert(canonicalFlags(balanced|fast,0)==fast);
    assert(canonicalFlags(fast,1u<<graphics::Roulette)==SPECTRAL_WALK);
    assert(canonicalFlags(fast|Reference,0)==(SPECTRAL_WALK|Reference));
    for(int bits=0;bits<8192;bits++) {
        int a=canonicalFlags(bits,0);
        assert(canonicalFlags(a,0)==a);
    }

    View a{}, b{};
    Settings last{1067,600,rgb,8,320,3u,true}, now=last;
    auto reuse=[&]() {return canReuse(now,last,a,b);};
    auto track=[&]() {return classify(now,last,a,b,reuse(),false,false,false,true);};
    assert(reuse() && track().still && !track().turn);
    now.bounces=10;
    now.medium|=0xabc00;
    now.flags^=Cache;
    assert(reuse());
    now.flags|=Reference;
    assert(!reuse());
    now=last;
    now.medium=0;
    assert(!reuse());
    now=last;
    now.grid=250;
    assert(!reuse());
    now=last;
    now.dlss=false;
    assert(!reuse());
    now=last;
    now.width-=1;
    assert(reuse() && !track().still && !track().turn);
    now=last;
    a[C_FLASH]=1;
    assert(!reuse());
    b=a;
    assert(reuse());
    a[C_STRIKE_POWER]=b[C_STRIKE_POWER]=2;
    assert(reuse());
    for(int i=C_STRIKE;i<=C_STRIKE_SEED;i++) {
        a[i]+=1;
        assert(!reuse());
        a[i]=b[i];
    }
    a=b={};
    a[C_FEATURES]=b[C_FEATURES]=SKY_MODEL;
    a[C_FEATURES]=SKY_MODEL|STELLAR_SKY;
    assert(!reuse());
    b=a;
    a[C_FEATURES]=SKY_MODEL|STELLAR_SKY|LUNAR_PROFILE;
    assert(!reuse());
    b=a;
    a[C_FEATURES]=SKY_MODEL|STELLAR_SKY|LUNAR_PROFILE|(7u<<MOON_SHIFT);
    assert(!reuse());
    b=a;
    assert(reuse());
    a[C_STARS]=.02f;
    assert(reuse() && !track().still);
    a=b={};
    a[C_DAYLIGHT]=.16f;
    assert(!reuse());
    a=b;
    a[C_UNDERWATER]=1;
    assert(!reuse());
    a=b;
    for(int i=C_FOG;i<CAMERA_FLOATS;++i) {
        a[i]=1;
        assert(!track().still);
        a[4]=.006f;
        assert(!track().turn);
        a=b;
    }
    a[C_TIME]=1;
    a[C_OFFSET_X]=18;
    a[C_HULL]=3;
    assert(track().still);
    a[4]=.006f;
    assert(!track().still && track().turn);
    a[12]=.003f;
    assert(!track().turn);
    a[12]=0;
    a[0]=.005f;
    assert(!track().turn);
    a=b;
    assert(!classify(now,last,a,b,true,false,true,false,true).still);
    assert(!classify(now,last,a,b,true,false,false,true,true).still);
    assert(!classify(now,last,a,b,true,false,false,false,false).still);
    now.dlss=last.dlss=false;
    now.flags=last.flags=Reference;
    assert(track().still);
    a[C_EV]=1;
    a[C_MANUAL]=2;
    assert(track().still && !track().turn);
    for (int i=0;i<CAMERA_FLOATS;i++) if(i!=C_EV && i!=C_MANUAL) {
        a[i]=1;
        assert(!track().still);
        a[i]=0;
    }
    a=b;
    a[C_OFFSET_X]=1;
    assert(!track().still);
    a=b;
    now.bounces++;
    assert(!reuse());
    now=last;
    now.medium+=256;
    assert(!reuse());
    std::puts("PASS canonical flags, reference, medium, motion, storm and lightning history");
}
