// g++ -std=c++17 -O2 tests/native/spray.cpp
#include "../../native/spray.h"
#include <cassert>
#include <cstdio>
#include <cstring>
#include <map>
#include <array>
using namespace weather;
static V p(const Vertex& a) { return vec(a.x,a.y,a.z); }
static float norm(V v) { return sqrtf(dot3(v,v)); }

int main() {
    using namespace spray;
    const V axis=vec(-1,0,0),u=vec(0,0,1),base=vec(16,4,7),wind=vec(0,0,.13f);
    int count=0;
    float error=0,delta=0;
    std::vector<Quad> cloud;
    for(unsigned i=0;i<16000;++i) {
        const unsigned id=key(29999733,29999776,int(i%4));
        const float t=i/1024.f;
        auto flight=[&](float clock) { return launch(id,i,clock,base,axis,u,wind,12.f,1.f); };
        const auto a=flight(t),b=flight(t+WEATHER_CYCLE);
        const float end=a.duration();
        assert(end>0.f && end<1.f && a.age>=0 && a.age<1.f);
        assert(fabsf(a.point(end).y-base.y)<.000002f);
        assert(a.age==b.age && norm(a.velocity-b.velocity)==0.f);
        if(a.age<.05f || a.age>=end-.05f) continue;
        ++count;
        cloud.clear();
        encode(cloud,a,.015f);
        assert(cloud.size()==4);
        const V center=a.point(a.age);
        const float dt=1.f/64.f;
        const auto previous=flight(t-dt);
        error=std::max(error,norm(center+cascade::sprayMotion(cloud[0],dt)-previous.point(previous.age)));
        assert(norm(cascade::sprayMotion(cloud[0],.25f))==0);
        for(int j=0;j<4;++j) {
            const auto& q=cloud[j];
            assert(q.material==cloud[0].material);
            assert(q.material==SPRAY_MATERIAL || q.material==LIQUID_DROP);
            assert(norm(p(q.v[2])-p(cloud[(j+1)&3].v[0]))==0);
            for(int k=0;k<2;++k) {
                V x=p(q.v[0]),y=p(q.v[1+k]),z=p(q.v[2+k]);
                assert(dot3(cross3(y-x,z-x),x-center)>0);
            }
        }
        auto area=[&] {
            auto v=cloud[0].v;
            return norm(p(v[0])-center)*norm(p(v[1])-center);
        };
        const float before=area();
        cloud.clear();
        encode(cloud,a,.049f);
        delta=std::max(delta,fabsf(1.f-area()/before));
    }
    // Refine the silhouette without charging a change in integrated
    // cross section. Count oriented edges to catch cracks or a bad pole.
    const Flight near{gray(0.f),vec(1.2f,3.3f,-.38f),.17f,.015f};
    const V p0=near.point(near.age),axisNear=unit(near.speed(near.age));
    float maxArea=0,minAligned=1;
    for(int step=0;step<31;++step) {
        const float exposure=.0025f*step;
        float firstArea=0;
        for(int lod=0;lod<3;++lod) {
            cloud.clear();
            encode(cloud,near,exposure,lod);
            assert(cloud.size()==(4u<<(lod*2)) && cloud[0].material==LIQUID_DROP);
            using Point=std::array<float,3>;
            std::map<std::pair<Point,Point>,int> edges;
            float total=0;
            const float stretch2=std::min(4.f,1.f+.38f*exposure*norm(near.speed(near.age))/near.radius);
            for(const auto& q:cloud) {
                for(const auto& v:q.v) {
                    V d=p(v)-p0;
                    V g=unit(d+axisNear*(dot3(d,axisNear)*(1.f/(stretch2*stretch2)-1.f)));
                    minAligned=std::min(minAligned,dot3(g,unit(cascade::sprayGradient(v.rgba))));
                }
                for(int i=0;i<4;++i) {
                    V a=p(q.v[i]),b=p(q.v[(i+1)&3]);
                    Point x{a.x,a.y,a.z},y{b.x,b.y,b.z};
                    assert(x!=y);
                    edges[{x,y}]++;
                    edges[{y,x}]--;
                }
                for(int k=0;k<2;++k) {
                    V a=p(q.v[0]),b=p(q.v[1+k]),c=p(q.v[2+k]);
                    V oriented=cross3(b-a,c-a);
                    assert(dot3(oriented,a-p0)>0);
                    total+=norm(oriented);
                }
            }
            for(auto& item:edges) assert(!item.second);
            if(!lod) firstArea=total;
            maxArea=std::max(maxArea,fabsf(1.f-total/firstArea));
        }
    }
    std::printf("LOD mean cross section drift %.7g, worst normal cosine %.8f\n",maxArea,minAligned);
    std::fflush(stdout);
    assert(maxArea<.004f && minAligned>.99996f);
    SurfaceAtlas atlas;
    atlas.begin(29999872,29999872,32);
    atlas.falls.sheets={{16,7,21,11,4,-1}};
    for(auto& cell:atlas.data) cell.water=4;
    const auto view=atlas.view(atlas.x,atlas.z,atlas.data.data());
    Controls c{base,wind,6.25f,.02f,false};
    generate(cloud,atlas,view,c);
    const auto snapshot=cloud;
    assert(cloud.size()>1000 && cloud.size()<100000);
    generate(cloud,atlas,view,c);
    assert(cloud.size()==snapshot.size() && !std::memcmp(cloud.data(),snapshot.data(),cloud.size()*sizeof(Quad)));
    auto shifted=atlas.view(atlas.x+16,atlas.z,atlas.data.data());
    c.eye.x-=16;
    generate(cloud,atlas,shifted,c);
    assert(cloud.size()==snapshot.size());
    for(size_t i=0;i<cloud.size();++i)
        assert(norm((p(cloud[i].v[0])+vec(16,0,0))-p(snapshot[i].v[0]))<.00001f);
    for(int z=0;z<32;++z) atlas.data[z*32+15].water=empty;
    generate(cloud,atlas,view,c);
    assert(cloud.empty());
    c.eye.x=-300;
    for(auto& col:atlas.data) col.water=4;
    generate(cloud,atlas,view,c);
    assert(cloud.empty());
    c.offline=true;
    generate(cloud,atlas,view,c);
    const auto final=cloud;
    assert(final.size()%64==0 && final.size()>=snapshot.size());
    c.eye=base;
    generate(cloud,atlas,view,c);
    assert(cloud.size()==final.size() && !std::memcmp(cloud.data(),final.data(),cloud.size()*sizeof(Quad)));
    std::printf("%d flights, %zu parcels over 14 m, motion %.7g, shutter area drift %.7g\n",
                count,cloud.size()/64,error,delta);
    std::fflush(stdout);
    assert(count>1200 && error<.00001f && delta<.003);
    std::puts("PASS ballistic spray, pause, rewind, winding, barriers, rebasing and shutter");
}
