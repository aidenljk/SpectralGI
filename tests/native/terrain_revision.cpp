// Every field except ordinary UVs participates in section identity.
#include "../../native/terrain_revision.h"
#include <cassert>
#include <cstdio>

int main() {
    std::vector<Quad> faces(65);
    for(unsigned i=0;i<faces.size();++i) {
        auto& f=faces[i];
        f.material=i%2?0:4;
        for(unsigned j=0;j<4;++j) f.v[j]={float(i),float(j),1,.5f,.3f,0xff243424u};
    }
    auto stamp=[&]{return terrainRevision::shape(faces.data(),unsigned(faces.size()));};
    const auto root=stamp();
    for(auto& f:faces) {
        for(auto& v:f.v) {
            v.u+=.123f;
            v.v+=3.f;
            assert(stamp()==root);
            for(auto p:{&v.x,&v.y,&v.z}) {
                const auto value=*p;
                *p=std::nextafter(value,100.f);
                assert(stamp()!=root);
                *p=value;
            }
            v.rgba^=0x2000000u;
            assert(stamp()!=root);
            v.rgba^=0x2000000u;
        }
        auto word=f.material;
        for(unsigned m:{1u,2u,3u,5u,6u,7u,8u,0x304u,0x704u,0x10005u,0xffffffu}) {
            f.material=m;
            auto modified=stamp();
            assert(modified!=root);
            f.v[1].u+=.1f;
            assert(stamp()!=modified);
        }
        f.material=word;
    }
    assert(stamp()==root);
    std::swap(faces[0],faces[32]);
    assert(stamp()!=root);
    std::swap(faces[0],faces[32]);
    assert(stamp()==root);
    assert(terrainRevision::shape(faces.data(),64)!=root);
    std::puts("PASS ordinary UV rebind, exact positions, material, tint, order and protected faces");
}
