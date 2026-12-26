#include "../../native/lightning.h"
#include <cassert>
#include <cstdio>
#include <cstring>

using namespace weather::storm;

static Point xyz(Vertex v) { return {v.x,v.y,v.z}; }
static float dot(Point p,Point q) { return p.x*q.x+p.y*q.y+p.z*q.z; }
static float area(const Quad& q) {
    const Point p=xyz(q.v[0]),a=xyz(q.v[1])-p,b=xyz(q.v[2])-p,c=xyz(q.v[3])-p;
    Point x=a.cross(b),y=b.cross(c);
    assert(x.length()>1.e-5 && y.length()>1.e-5 && dot(x,y)>0);
    return .5f*(x.length()+y.length());
}
int main() {
    assert(encodedEmission(5u)==5.f && encodedEmission(5u|(1u<<8))==.25f);
    assert(encodedEmission(5u|UNIFORM_EMITTER|(8191u<<19))==8191.f);
    size_t count=0;
    float maximum=0;
    for(unsigned seed=0;seed<80;seed++) for(float extent: {2.f,18.f,137.f,384.f}) {
        Stroke a{seed,{}},b{seed,{}};
        Point origin{7.f,71.f,-2.f};
        a.generate(origin,71.f+extent,1500);
        b.generate(origin,71.f+extent,1500);
        assert(a.faces.size()==(extent>=48.f?912:234) && a.faces.size()==b.faces.size());
        assert(!std::memcmp(a.faces.data(),b.faces.data(),a.faces.size()*sizeof(Quad)));
        assert(!std::memcmp(a.light.data(),b.light.data(),sizeof(a.light)));
        for(const F4& p:a.light) {
            assert(std::isfinite(p.x+p.y+p.z+p.w) && p.w>0.f);
            assert(p.y>origin.y && p.y<origin.y+extent);
        }
        float power=0;
        for(size_t i=0;i<a.faces.size();i++) {
            const auto& q=a.faces[i];
            assert((q.material&255)==5 && (q.material&UNIFORM_EMITTER));
            assert(((q.material>>16)&3)==0);
            for(Vertex v:q.v) assert((v.rgba>>24)==0);
            const Quad& next=a.faces[(i/3)*3+(i+1)%3];
            assert((xyz(q.v[1])-xyz(next.v[0])).length()==0);
            assert((xyz(q.v[2])-xyz(next.v[3])).length()==0);
            power+=area(q)*encodedEmission(q.material);
            ++count;
        }
        assert(std::isfinite(power) && power>0);
        maximum=std::max(maximum,power);
    }
    std::printf("PASS %zu emitter quads, max integrated radiance %.4f\n",count,maximum);
}
