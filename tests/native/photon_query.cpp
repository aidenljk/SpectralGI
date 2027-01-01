#include "../../native/photon_query.cuh"
#include "../../native/water_segment.cuh"
#include <cassert>
#include <cstdio>

static V point(unsigned& seed,float bound) {
    V p{};
    p.x=(2*random01(seed)-1)*bound;
    p.y=(2*random01(seed)-1)*bound;
    p.z=(2*random01(seed)-1)*bound;
    return p;
}

int main() {
    unsigned seed=731873,total=0,visited=0,accepted=0,plane=0;
    for(int i=0;i<400000;++i) {
        const float radius=exp2f(10.f*random01(seed)-9.f);
        const float s=.5f/radius;
        const float end=exp2f(16.f*random01(seed)-5.f);
        const auto plan=waterBeam::schedule(end,radius);
        const int j=int(random01(seed)*plan.queries)%plan.queries;
        const int m=waterBeam::choose(plan,j,random01(seed));
        const V origin=point(seed,700.f), o=point(seed,500.f);
        const V d=unit(point(seed,1.f));
        const V p=o+d*((m+.5f)*plan.step);
        const V local=(p-origin)*s;
        const float padded=photonQuery::paddedRadius2(radius,s,o,origin,end);
        const V n=i%4==0?d:vec(0.f,1.f,0.f);
        const float thickness=.001f*s+2.f*(sqrtf(padded)-radius*s);
        for(int cell=0;cell<8;++cell) {
            int x=int(floorf(local.x-.5f))+(cell&1);
            int y=int(floorf(local.y-.5f))+((cell>>1)&1);
            int z=int(floorf(local.z-.5f))+(cell>>2);
            visited+=photonQuery::touches(local,x,y,z,padded);
            plane+=photonQuery::touches(local,x,y,z,padded) && photonQuery::meetsPlane(local,x,y,z,n,thickness);
            ++total;
        }
        V patch=p+unit(cross3(n,point(seed,1.f)))*radius+n*(.00099f*random01(seed));
        V a=(patch-origin)*s;
        if(fabsf(dot3(n,patch-p))<.001f)
            assert(photonQuery::meetsPlane(local,int(floorf(a.x)),int(floorf(a.y)),int(floorf(a.z)),n,thickness));
        // Probe close to the transverse rim and the shared slice boundary.
        V tangent=unit(cross3(d,point(seed,1.f)));
        V v=o+d*((float(m)+((i&1)?.99999f:.00001f))*plan.step)+
            tangent*(.8660254f*radius*((i&2)?1.f:random01(seed)));
        V q=v-o;
        float t=dot3(q,d);
        V off=q-d*t;
        if(t<0.f || t>=end || waterBeam::locate(plan,t)!=m || dot3(off,off)>.75f*radius*radius) continue;
        V address=(v-origin)*s;
        assert(photonQuery::touches(local,int(floorf(address.x)),int(floorf(address.y)),
                                    int(floorf(address.z)),padded));
        ++accepted;
    }
    assert(accepted>110000 && plane<visited && visited<total);
    std::printf("PASS %u/%u volume and %u/%u surface candidate buckets, %u contributing edge samples retained\n",
                visited,total,plane,total,accepted);
}
