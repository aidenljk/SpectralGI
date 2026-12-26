// A direct two-pass reference for the exact recurrences used by the GPU.
#include "../../native/adaptive_moments.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>

static void near(double got,double expected,double tolerance) {
    if(std::abs(got-expected)>tolerance*std::abs(expected)+1.e-12 || !std::isfinite(got)) {
        std::fprintf(stderr,"got %.12g, expected %.12g\n",got,expected);
        assert(false);
    }
}

static void exercise(int count,float offset,float spread) {
    float m[CAND_STRIDE]{},cell[ADAPT_MOMENTS]{},photons[PHOTON_STATS]{};
    std::vector<V> samples;
    std::vector<float> weights;
    double ref[3]{};
    unsigned seed=53247u;
    float raw=0.f,raw2=0.f;
    double total=0.;
    for(int i=0;i<count;++i) {
        const float x=(i&1)?-spread:spread;
        const float y=spread*(2.f*random01(seed)-1.f);
        const V c=vec(offset+x,-offset*.25f+y,2.f*offset-x);
        const float w=float(1+(i%11))*((i&1)?.03125f:2.f);
        samples.push_back(c); weights.push_back(w);
        ref[0]+=c.x; ref[1]+=c.y; ref[2]+=c.z;
        candAdd(m,c);
        cell[0]=c.x*16.f; cell[1]=16.f; foldTileMean(cell);
        raw+=c.x; raw2+=c.x*c.x;
        photonAdd(photons,c,w);
        total+=w;
    }
    for(double& v:ref) v/=count;
    assert(m[CS_N]==count && cell[4]==count && photons[8]==count);
    assert(cell[0]==0 && cell[1]==0 && photons[7]==total);
    double m2=0,weighted=0,tile=0;
    for(int i=0;i<count;++i) {
        const double x=samples[i].x-ref[0],y=samples[i].y-ref[1],z=samples[i].z-ref[2];
        const double d=.2126*x*x+.7152*y*y+.0722*z*z;
        m2+=d; weighted+=weights[i]*d; tile+=x*x;
    }
    near(candidateMse(m,ref),m2/count,.001);
    near(tileMeanError2(cell),count>1?tile/(count*(count-1.)):0.,.001);
    near(photonVariation(photons),count>1?weighted/(count-1.):0.,.003);
    ref[0]+=4.;
    near(candidateMse(m,ref),m2/count+.2126*16,.001);
    if(offset>1000 && spread>0) {
        const double old=raw2/count-(raw/count)*(raw/count);
        std::printf("bright signal, two-pass %.9g, raw moments %.9g, centred %.9g\n",
                    tile/count,old,tileMeanError2(cell)*(count-1.));
        assert(std::abs(old-tile/count)>.5*tile/count);
    }
}

int main() {
    exercise(1,1.f,1.f);
    exercise(4096,1048576.f,0.f);
    exercise(16384,8192.f,.5f);
    exercise(8192,0.f,32.f);
    float tile[ADAPT_MOMENTS]={0,0,1,2,3};
    foldTileMean(tile);
    assert(tile[2]==1 && tile[3]==2 && tile[4]==3);
    float m[PHOTON_STATS]={};
    photonAdd(m,vec(1,1,1),0.f);
    assert(m[8]==0 && photonVariation(m)==0.);
    std::puts("PASS centred spectral, tile and unequal photon moments");
}
