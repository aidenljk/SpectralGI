#include "../../native/transport/recon_domain.h"
#include <cassert>
#include <cstdio>
#include <algorithm>

int main() {
    // Both hits pass the old camera-distance test at 600 m.
    Quad a{{{0,0,0},{0,0,1},{1,0,1},{1,0,0}},3};
    Quad b=a;
    for(auto& v:b.v) { v.x+=1.f; v.y=.25f; }
    assert(.25f<600.f*.001f && !reconDomain::commonPlane(a,0,b,0));
    for(auto& v:b.v) v.y=0.f;
    assert(reconDomain::commonPlane(a,1,b,0));
    std::swap(b.v[1],b.v[3]);
    assert(!reconDomain::commonPlane(a,0,b,1));
    b=a; b.v[1].y=.01f;
    assert(!reconDomain::commonPlane(a,0,b,0) && reconDomain::commonPlane(a,0,b,1));
    b=a; b.material=3u|(17u<<16);
    assert(!reconDomain::commonPlane(a,0,b,0));
    const reconDomain::Facet f{13,24};
    assert(reconDomain::same(f,13,24));
    assert(!reconDomain::same(f,14,24) && !reconDomain::same(f,13,25));

    // An equivalence class must not depend on the starting lane. Include
    // flat, sloped, degenerate, flipped and optically distinct triangles.
    Quad family[6]={a,a,a,a,a,a};
    for(auto& v:family[1].v) v.y+=1.f/256.f;
    family[2].v[2]=family[2].v[0];
    family[3].v[1].y=.01f;
    std::swap(family[4].v[1],family[4].v[3]);
    family[5].material=3u|(17u<<16);
    auto pairs=[&](int i,int j) { return reconDomain::commonPlane(family[i/2],i,family[j/2],j); };
    for(int i=0;i<12;++i) for(int j=0;j<12;++j) {
        assert(pairs(i,j)==pairs(j,i));
        if(pairs(i,j))
            for(int k=0;k<12;++k) assert(!pairs(j,k) || pairs(i,k));
    }
    assert(!pairs(4,4) && !pairs(6,0) && pairs(7,0));
    std::puts("Symmetric, transitive classes of coplanar interfaces");
}
