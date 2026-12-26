// No GPU or game needed. These are geometry decisions, independent
// of which primitive an acceleration structure visits first.
#include "../../native/solid_seams.h"
#include <cassert>
#include <cstdio>

namespace {
using solidSeams::Layout;
using solidSeams::Builder;
Quad face(int axis,float plane,bool positive,unsigned material=1,float end=.5625f) {
    Quad q{};
    q.material=material;
    for(int i=0;i<4;++i) {
        int j=positive?i:3-i;
        float xyz[3]{};
        xyz[axis]=plane;
        xyz[(axis+1)%3]=j==1 || j==2?end:.4375f;
        xyz[(axis+2)%3]=j>=2?.8125f:.375f;
        q.v[i]={xyz[0],xyz[1],xyz[2],0,0,~0u};
    }
    return q;
}

std::vector<unsigned> hidden(const Layout* layout) {
    std::vector<unsigned> ids;
    if(layout) layout->suppress([&](unsigned id){ids.push_back(id);});
    std::sort(ids.begin(),ids.end());
    return ids;
}

std::unique_ptr<Layout> half(int axis,bool high,unsigned material=1) {
    Builder b;
    b.add(face(axis,high?16:0,high,material),9);
    b.add(face(axis,high?15:1,!high,material),17);
    return b.finish();
}

void border(int axis) {
    const auto lo=half(axis,true),hi=half(axis,false),other=half(axis,false,6);
    assert(lo && hi && other && hidden(lo.get()).empty());
    const Layout* loaded=nullptr;
    auto lookup=[&](int side){ assert(side==axis*2+1); return loaded; };
    assert(!lo->refresh(lookup));
    loaded=hi.get();
    assert(lo->refresh(lookup));
    assert(!lo->refresh(lookup));
    assert(hi->refresh([&](int side){ assert(side==axis*2); return lo.get(); }));
    assert(hidden(lo.get())==std::vector<unsigned>{9} && hidden(hi.get())==std::vector<unsigned>{9});
    loaded=other.get();
    assert(lo->refresh(lookup) && hidden(lo.get()).empty());
    loaded=hi.get();
    assert(lo->refresh(lookup));
    loaded=nullptr;
    assert(lo->refresh(lookup) && hidden(lo.get()).empty());
}

void local(int axis,unsigned a,unsigned b,bool same) {
    Builder stack;
    for(unsigned j=0;j<3;++j) {
        const unsigned m=j==1?b:a;
        stack.add(face(axis,4+j,false,m),2*j);
        stack.add(face(axis,5+j,true,m),2*j+1);
    }
    auto result=stack.finish();
    assert(hidden(result.get())==(same?std::vector<unsigned>{1,2,3,4}:std::vector<unsigned>{}));
}

void ambiguous(int axis) {
    Builder isolated;
    isolated.add(face(axis,3,true),0);
    isolated.add(face(axis,3,false),1);
    assert(hidden(isolated.finish().get()).empty());
    for(int mode=0;mode<7;++mode) {
        Builder b;
        b.add(face(axis,2,false),1);
        b.add(face(axis,3,true),2);
        Quad q=face(axis,3,false);
        if(mode==0) q=face(axis,3.00001f,false);
        if(mode==1) q=face(axis,3,true);
        if(mode==2) q=face(axis,3,false,1,.5f);
        if(mode==3) q.v[3]=q.v[2];
        if(mode==4) q.v[0].rgba=0x06ffffffu;
        if(mode==5) std::swap(q.v[0],q.v[1]);
        if(mode==6) b.add(q,7);
        b.add(q,3);
        b.add(face(axis,4,true),4);
        assert(hidden(b.finish().get()).empty());
    }
}
}

int main() {
    for(int axis=0;axis<3;++axis) {
        border(axis);
        ambiguous(axis);
        local(axis,1,1,true);
        local(axis,6,6,true);
        local(axis,0x34567802u,0x34567802u,true);
        local(axis,0x34567802u,0x34567902u,false);
        local(axis,1,6,false);
        local(axis,3,3,false);
        local(axis,7,7,false);
    }
    std::puts("PASS identical solid seams, unmatched sheets, contact materials and neighbour edits");
}
