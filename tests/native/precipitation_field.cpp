// CPU counterpart of the sampled phase field, including the physical
// droplet sites and derivatives of the capillary wave packets.
#include "../../native/rain_glass.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <limits>

using namespace climate;

static Field split() {
    float record[Floats]={-73913.f,1.f,-30.f,-30.f,-30.f,4.f};
    for(int i=0;i<Count;i++) {
        unsigned k=i%16<8?Rain:i/256<8?Dry:Snow;
        record[6+i/12]+=float(k<<(2*(i%12)));
    }
    Field f{},bad{};
    assert(f.decode(record));
    assert(f.phases==(Rain|Snow));
    for(float value:{-1.f,.5f,3.f,12.f,1.e12f,std::numeric_limits<float>::quiet_NaN()}) {
        record[6]=value;
        assert(!bad.decode(record));
    }
    record[6]=0;
    record[Floats-1]=256;
    assert(!bad.decode(record));
    return f;
}

static Slopes wavesAt(V p,const WaveField& w) {
    Slopes s{};
    rainRipples<true>(s,p,w);
    return s;
}

int main() {
    auto field=split();
    assert(field.weight(Dry,0,0,0)==.25f && field.weight(Snow,0,0,0)==.25f);
    assert(field.weight(Rain,-1.e7f,1.e7f,0)==1.f && field.weight(Snow,30,30,0)==1.f);
    WaveField uniform{};
    uniform.rain=4.24f;
    uniform.clock=21.25f;
    WaveField local=uniform;
    local.climate=&field;
    int caps=0;
    double variance=0;
    unsigned seed=33849;
    for(int i=0;i<8192;i++) {
        V p=vec(-4.f,4.f+random01(seed),2.f*random01(seed)),q=p+vec(8,0,0);
        V a,b;
        const V n=vec(1,0,0);
        const bool wet=rainGlass::relief(a,p,n,uniform,1.f,8.f,PI);
        assert(wet==rainGlass::relief(b,p,n,local,1.f,8.f,PI));
        if(wet) {
            assert(dot3(a-b,a-b)==0);
            caps++;
        }
        assert(!rainGlass::relief(b,q,n,local,1.f,8.f,PI));
        const float x=random01(seed)*80.f-40.f,y=random01(seed)*64.f-32.f;
        const float sum=field.weight(Dry,x,y,p.z)+field.weight(Rain,x,y,p.z)+field.weight(Snow,x,y,p.z);
        assert(std::abs(sum-1.f)<2.e-6f);
        const auto r=wavesAt(p,uniform),s=wavesAt(p,local),d=wavesAt(q,local);
        assert(r.x==s.x && r.z==s.z && r.xx==s.xx && r.zz==s.zz && r.zx==s.zx && r.xz==s.xz);
        assert(d.x==0 && d.z==0 && d.xx==0 && d.zz==0 && d.xz==0 && d.zx==0);
        variance+=s.x*s.x+s.z*s.z;
    }
    std::printf("%d wet caps, %.6g rain RMS\n",caps,std::sqrt(variance/8192));
    assert(caps>500 && variance>.1);
    puts("PASS regional rain, glass and wave derivatives");
}
