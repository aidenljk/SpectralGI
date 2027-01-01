#include "../../native/panel_models.h"
#include <cassert>
#include <cstdio>
#include <limits>

using namespace panelModel;

static void verify(const std::vector<Quad>& input,const Plan& plan) {
    unsigned at=plan.prefix;
    for (const auto& copy:plan.copies) {
        assert(copy.first==at);
        for (Quad q:plan.models[copy.model].faces) {
            for (auto& v:q.v) {
                v.x+=copy.offset[0]; v.y+=copy.offset[1]; v.z+=copy.offset[2];
                if (copy.flat) v.rgba=copy.tint;
            }
            assert(at<input.size() && !std::memcmp(&q,&input[at++],sizeof(Quad)));
        }
    }
    assert(at==input.size());
}
static void tie() {
    // At x=2, the extracted centre lies on the boundary between two
    // representable sums at x=4. Half-way rounding picks the wrong bin.
    constexpr float a=0x1.000042p-4f;
    Model left,right,tmp;
    left.faces.resize(1); right.faces.resize(1);
    left.faces[0].v[0].x=(a+2.f)-2.f;
    right.faces[0].v[0].x=(a+4.f)-4.f;
    left.key({2,0,0}); right.key({4,0,0});
    auto old=left;
    assert(!left.reproduces(right) && !right.reproduces(left));
    assert(left.merge(right,tmp));
    assert(left.reproduces(old) && left.reproduces(right));
}

int main() {
    tie();
    std::vector<Quad> section(3);
    for (unsigned z=0;z<16;++z) for (unsigned x=0;x<16;++x) for (unsigned f=0;f<8;++f) {
        Quad q{};
        q.material=0x704 | 9u<<16;
        for (int k=0;k<4;++k) {
            auto& v=q.v[k];
            v.u=k==1 || k==2; v.v=k>1;
            v.x=x+v.u; v.y=3.f+v.v;
            v.z=z+.25f+.0625f*f;
            v.rgba=0xff009933u+x+256*z;
        }
        section.push_back(q);
    }
    const auto plan=collect(section.data(),unsigned(section.size()));
    assert(plan.prefix==3 && plan.models.size()==1 && plan.copies.size()==256);
    verify(section,plan);
    auto branches=section;
    for (size_t i=3; i<branches.size(); i+=8)
        for (unsigned j=0; j<4; ++j) branches[i+j].material=0x204u;
    auto supports=collect(branches.data(),unsigned(branches.size()));
    assert(supports.copies.size()==256 && supports.models.size()==1);
    verify(branches,supports);
    branches.back().material=0x50204u;
    assert(!isPanel(branches.back()));
    // A pair of outward sheets in the middle of a branch has a centre
    // in the neighbouring cell. Geometry may overhang the section itself.
    auto wide=section;
    for (size_t i=3;i<wide.size();i+=8)
        for (size_t t:{i+4,i+5}) for (auto& v:wide[t].v) v.x+=1.f;
    auto canopy=collect(wide.data(),unsigned(wide.size()));
    assert(canopy.copies.size()==256 && canopy.models.size()==1);
    verify(wide,canopy);
    // A sprig may start *outside* either edge of its owning section.
    // Pair inward and outward faces so the mean remains in the owner.
    auto span=section;
    for (size_t i=3;i<span.size();i+=8) {
        span[i].material=0x8204;
        for (int j=0;j<4;++j) for (auto& v:span[i+j].v)
            v.x+=j<2?1.f:-1.f;
    }
    auto marked=collect(span.data(),unsigned(span.size()));
    assert(marked.copies.size()==256 && marked.models.size()==1);
    verify(span,marked);
    // A malformed or unbounded run can always stay uninstanced.
    for (size_t i=11;i<span.size();i+=8) span[i].material=0x204;
    assert(collect(span.data(),unsigned(span.size())).copies.empty());
    // Several distinct dense models. Three occurrences per variant are
    // worth sharing here. A one-off with the same positions but different
    // colour, UVs, material or altered anchors is never silently snapped.
    std::vector<Quad> complex;
    for (int x=0;x<15;++x) for (int f=0;f<32;++f) {
        auto q=wide[3+8*x+(f%8)];
        q.material|=(x%5)<<20;
        for (auto& v:q.v) v.y+=.125f*(f/8);
        complex.push_back(q);
    }
    auto many=collect(complex.data(),unsigned(complex.size()));
    assert(many.copies.size()==15 && many.models.size()==5);
    verify(complex,many);
    for (size_t i=0;i<complex.size();++i) complex[i].v[0].u=float(i);
    assert(collect(complex.data(),unsigned(complex.size())).copies.empty());
    // Three two-sided fronds per block after dropping exact backfaces.
    std::vector<Quad> fronds;
    for (size_t i=3;i<section.size();i+=8)
        fronds.insert(fronds.end(),section.begin()+i,section.begin()+i+3);
    auto leaves=collect(fronds.data(),unsigned(fronds.size()));
    assert(leaves.models.size()==1 && leaves.copies.size()==256);
    verify(fronds,leaves);
    fronds.pop_back();
    assert(collect(fronds.data(),unsigned(fronds.size())).copies.empty());
    // Actual baked rotations produce hundreds of slightly different float
    // representations. Begin with the coarsest x coordinates and fine z.
    auto angled=section;
    for (int z=0,at=3;z<16;++z) for(int x=15;x>=0;--x) for(int f=0;f<8;++f,++at) {
        for(auto& v:angled[at].v) {
            v.x=x+(v.u?.85112274f:.14401591f);
            v.z=z+(v.u?.14887729f:.85598409f);
            v.y+=.03751f;
        }
    }
    auto recovered=collect(angled.data(),unsigned(angled.size()));
    assert(recovered.models.size()==1 && recovered.copies.size()==256);
    verify(angled,recovered);
    // A genuine subpixel displacement remains a different placement.
    auto& x0=angled[3+15*8].v[0].x;
    x0=std::nextafter(x0,1.f);
    auto changed=collect(angled.data(),unsigned(angled.size()));
    assert(changed.models.size()==2);
    verify(angled,changed);
    section[3].v[1].rgba^=1u;
    section[11].v[2].u=.75f;
    section[19].material^=1u<<16;
    auto variants=collect(section.data(),unsigned(section.size()));
    assert(variants.models.size()==4);
    verify(section,variants);
    section.back().material=4;
    assert(collect(section.data(),unsigned(section.size())).copies.empty());
    section.back().material=0x304;
    section.back().v[0].x=std::numeric_limits<float>::quiet_NaN();
    assert(collect(section.data(),unsigned(section.size())).copies.empty());
    for (size_t i=0;i<section.size();++i) section[i].v[0].z=100.f;
    assert(collect(section.data(),unsigned(section.size())).copies.empty());
    std::puts("PASS translated panel keys, placement tints and byte-exact model expansion");
}
