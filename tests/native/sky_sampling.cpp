// Keep the reverse MIS distribution identical to the actual choices
// of the sky sampler. Exercise both the CDF construction and directions.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
#include <ctime>
static Params params{};
#include "../../native/scene.cuh"
#include <cassert>
#include <cstdio>

static F4 table[dome::cells];
static float cdf[ENV_CDF];
static void build(int mode) {
    for(int y=0;y<ENV_H;++y) {
        for(int x=0;x<ENV_W;++x) {
            float value=1.f;
            if(mode==1 && !x && y==ENV_H/2) value=1.e8f;
            if(mode==2 && !y) value=4096.f;
            if(mode==3 && (x+y)%2) value=1.e6f;
            if(mode==4) value=0.f;
            table[y*ENV_W+x]=dome::cell(y,value);
        }
        dome::rowCdf(table,cdf,y);
    }
    // Vary the order of the final pass. As on the GPU, no row can
    // depend on the normalized result of any other row.
    for(int j=0;j<ENV_H;++j) dome::finishRow(table,cdf,(j*37)%ENV_H);
    params.env=table; params.envCdf=cdf;
}

static void check(int mode) {
    build(mode);
    double total=0.;
    int previous=0;
    for(int i=0;i<dome::cells;++i) {
        int end=int(cdf[i]*dome::tickets);
        F4 e=table[i];
        double weight=(end-previous)*double(dome::step);
        assert(end>previous && std::isfinite(e.w) && e.w>0.f);
        // Independent double-precision cell area in steradians.
        double theta=std::acos(-1.)/ENV_H;
        const int j=i/ENV_W;
        const double area=2.*std::acos(-1.)/ENV_W*(std::cos(j*theta)-std::cos((j+1)*theta));
        assert(std::abs(e.w*area/weight-1)<2.e-5);
        total+=e.w*area;
        for(int ticket:{previous,end-1}) for(float u:{0.f,.5f,1.f-dome::step}) {
            float pdf=0.f;
            V wi=envSampleDirection(ticket*dome::step,u,1.f-u,pdf);
            assert(dome::index(wi)==i && envPdf(wi)==pdf && pdf==e.w);
        }
        if(j==0) {
            const V pole=dome::direction(i%ENV_W,i/ENV_W,e,0.f,0.f);
            const V next=dome::direction(i%ENV_W,i/ENV_W,e,.5f,dome::step);
            assert(dome::index(pole)==i && dome::index(next)==i);
            const float r=pole.x*pole.x+pole.z*pole.z;
            assert(r>0.f && r<1.e-12f && r<next.x*next.x+next.z*next.z);
        }
        previous=end;
    }
    assert(previous==dome::tickets && std::abs(total-1)<2.e-6);
    unsigned seed=99987;
    double mean=0.,sq=0.,err=0.;
    constexpr int N=1<<21;
    for(int i=0;i<N;++i) {
        V wi,L; float pdf;
        assert(sampleEnv(seed,wi,L,pdf));
        assert(pdf>0.f && std::isfinite(pdf));
        float other=envPdf(unit(wi));
        err=std::max(err,std::abs(1.-other/pdf));
        const double x=1./(4.*PI*pdf);
        mean+=x/N;
        sq+=x*x/N;
    }
    std::printf("sky %d mass %.9g reverse %.7g mean %.7g variance %.7g\n",mode,total,err,mean,sq-mean*mean);
    std::fflush(stdout);
    assert(err==0.);
    if(mode==0 || mode==4) assert(std::abs(mean-1)<.001 && sq-mean*mean<1.e-5);
}

int main() {
    F4 sky=four(gray(1.f),1.f);
    params.sky.map=&sky; params.sky.width=params.sky.height=1;
    for(int mode=0;mode<5;mode++) check(mode);
    std::puts("PASS sky cell ticket support, solid angle and MIS reciprocity");
}
