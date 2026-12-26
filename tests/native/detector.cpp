#include "../../native/optics.cuh"
#include "../../native/transport/detector.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <vector>

using namespace detector;

struct Point {
    float d[11];
    Point(unsigned p,unsigned seed,unsigned i) {
        Sampler rng(p,seed,i);
        d[0]=rng.next(); d[1]=rng.next(); d[2]=rng.get<2>();
        d[3]=rng.next(); d[4]=rng.next();
        d[5]=rng.get<Light>(); d[6]=rng.get<Component>();
        d[7]=rng.get<BsdfU>(); d[8]=rng.get<BsdfV>();
        d[9]=rng.get<InterfaceA>(); d[10]=rng.get<InterfaceB>();
        assert(d[0]==rng.get<0>() && d[1]==rng.get<1>() && d[3]==rng.get<3>() && d[4]==rng.get<4>());
        for(const float x:d) assert(x>=0 && x<1);
    }
};

static void cells(const std::vector<Point>& points,int m,int a,int b,int t) {
    const int bins=1<<(m-t), n=1<<m;
    std::vector<unsigned> hits(bins);
    for(int width=1;width<=bins;width*=2) {
        std::fill(hits.begin(),hits.end(),0u);
        const int height=bins/width;
        for(int i=0;i<n;++i) {
            const Point& p=points[i];
            hits[int(width*p.d[a])+width*int(height*p.d[b])]++;
        }
        for(unsigned h:hits) assert(h==1u<<t);
    }
}

static double smooth(unsigned seed, bool digital) {
    double error=0;
    for(unsigned p=0;p<1024;p++) {
        double sum=0;
        unsigned state=hash32(p+seed);
        for(unsigned i=0;i<256;i++) {
            Point s(p,seed,i);
            if(!digital) for(auto& x:s.d) x=random01(state);
            sum+=s.d[0]*s.d[1]*(.25+s.d[2])*(1+s.d[3])*(1+s.d[4]);
        }
        double e=sum/256. - .25*.75*1.5*1.5;
        error+=e*e;
    }
    return error/1024.;
}

// Shared with SampleSequenceTest. Cover every column across an entire
// block and include the new scramble at the next block boundary.
static unsigned fingerprint() {
    unsigned h=2166136261u;
    for(unsigned i=0;i<=65536;++i)
        for(float v:Point(33107u,0xa43e52f1u,i).d) h=(h^unsigned(v*16777216.f))*16777619u;
    return h;
}

int main() {
    assert(fingerprint()==0x23010802u);
    for(unsigned base:{0u,1u<<16,0xffff0000u}) {
        std::vector<Point> points;
        for(unsigned i=0;i<65536;i++) points.emplace_back(3367u,17u,base+i);
        for(int m=1;m<=16;m++) {
            cells(points,m,0,1,0);
            for(int a=0;a<5;a++) for(int b=a+1;b<5;b++) {
                const int t=a==0&&b==1?0:b==2?1:a==2?3:2;
                if(m>t) cells(points,m,a,b,t);
            }
            for(int d=0;d<11;++d) {
                std::vector<bool> bins(1<<m);
                for(int i=0;i<(1<<m);++i) {
                    int j=int(points[i].d[d]*(1<<m));
                    assert(!bins[j]);
                    bins[j]=true;
                }
            }
        }
    }
    Point a(3,5,191),b(3,5,191+65536),c(3,5,191+2*65536);
    for(int k=0;k<11;k++) assert(a.d[k]!=b.d[k] && a.d[k]!=c.d[k]);
    double iid=smooth(2103,false),net=smooth(2103,true);
    std::printf("smooth MSE random %.8g digital %.8g ratio %.6g\n",iid,net,net/iid);
    assert(net < iid*.1);
    std::puts("PASS detector projections and digital scrambles");
}
