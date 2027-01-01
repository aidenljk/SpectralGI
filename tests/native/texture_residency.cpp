#include "../../native/texture_residency.h"
#include <cassert>
#include <cstdio>
#include <limits>
#include <random>

using namespace residency;

static Quad face(float u,float v,float du,float dv) {
    Quad q{};
    for (unsigned i=0;i<4;++i) {
        q.v[i].u=u+du*float(i==1 || i==2);
        q.v[i].v=v+dv*float(i>=2);
    }
    return q;
}

static int checked{};
static std::vector<unsigned> device(const Cache& cache,const unsigned char* direct,
                                    const materialPage::Plane* p=nullptr) {
    auto device=cache.table;
    device.resize(cache.size()/4);
    for (unsigned i=0;i<cache.slots.size();i+=13)
        cache.pack(i,std::min(13u,unsigned(cache.slots.size())-i),
                   reinterpret_cast<unsigned char*>(device.data())+cache.header()+i*bytes,direct,p);
    return device;
}
static void subset(unsigned w,unsigned h,unsigned rows) {
    Cache c;
    c.start(w,h,rows);
    std::vector<unsigned> raw(size_t(w)*h),material(raw.size());
    for(unsigned i=0;i<raw.size();++i) {
        raw[i]=i*1356981u;
        material[i]=((i&15)<<24)|(i/w&63u);
    }
    const auto* rgba=reinterpret_cast<const unsigned char*>(raw.data());
    auto compressed=materialPage::Plane::build(reinterpret_cast<const unsigned char*>(material.data()),w,h,0,0,true);
    std::mt19937 rng(7392);
    std::vector<Quad> quads;
    for (unsigned k=0;k<135;++k)
        quads.push_back(face(float(int(rng()%w)-12)/w,float(int(rng()%h)-16)/rows,
                             (int(rng()%123)-54.f)/w,(int(rng()%127)-54.f)/rows));
    // Include derivatives at exactly aligned seams and the last padded rows.
    quads.push_back(face(.25f,.5f,.25f,-.05f));
    quads.push_back(face(.98f,float(h-3)/rows,.02f,2.f/rows));
    auto ids=c.measure(quads.data(),unsigned(quads.size()));
    c.retain(ids); c.retain(ids); c.release(ids);
    assert(c.resolve()==0 && !c.changed());
    const auto base=device(c,rgba),pbr=device(c,nullptr,&compressed);
    const unsigned layout=(c.shift<<2)|materialPage::Albedo|1;
    auto check=[&](int x,int y) {
        const unsigned p=std::clamp(x,0,int(w-1))+std::clamp(y,0,int(h-1))*w;
        assert(materialPage::read(base.data(),p,layout,materialPage::Albedo)==raw[p]);
        assert(materialPage::read(pbr.data(),p,layout,1)==material[p]);
        assert(materialPage::read(material.data(),p,layout,2)==material[p]);
        ++checked;
    };
    for (const auto& q:quads) for (unsigned j=0;j<500;++j) {
        float b=(rng()&65535)/65535.f;
        float d=std::min(1.f-b,(rng()&65535)/65535.f);
        const auto& a=q.v[0]; const auto& p=q.v[1+(j&1)]; const auto& t=q.v[2+(j&1)];
        const int x=int((a.u+b*(p.u-a.u)+d*(t.u-a.u))*w);
        const int y=int((a.v+b*(p.v-a.v)+d*(t.v-a.v))*rows);
        check(x,y);
        check((x&~1)+1,y&~1);
    }
    unsigned last=w*h-1;
    raw[last]^=0xa32397u;
    c.edit(w-1,h-1,1,1);
    c.edit(w-1,h-1,1,1);
    auto first=c.resolve();
    assert(first==c.slots.size() && c.patches.size()==1 && c.materialPatches.empty());
    auto patch=base;
    auto slot=c.patches[0];
    c.pack(slot,1,reinterpret_cast<unsigned char*>(patch.data())+c.header()+slot*bytes,rgba);
    assert(materialPage::read(patch.data(),last,layout,materialPage::Albedo)==raw[last]);
    assert(!c.changed());
    // A mixed update must keep the paired change even if colour arrived first.
    // Fresh animation on the next draw has no material payload.
    for (bool pairedFirst:{false,true}) {
        c.edit(w-1,h-1,1,1,pairedFirst);
        c.edit(0,0,1,1);
        c.edit(w-1,h-1,1,1,!pairedFirst);
        c.edit(w-1,h-1,1,1,true);
        first=c.resolve();
        assert(first==c.slots.size());
        assert(c.patches.size()==2 && c.materialPatches.size()==1 && c.materialPatches.front()==slot);
        c.edit(w-1,h-1,1,1);
        first=c.resolve();
        assert(first==c.slots.size() && c.patches.size()==1 && c.materialPatches.empty());
    }
    // Rebuilding the table will send every plane, with no stale patches.
    c.edit(0,0,1,1,true);
    c.refresh();
    first=c.resolve();
    assert(first==0 && c.patches.empty() && c.materialPatches.empty());
    c.release(ids);
    assert(c.visible()==1);
    c.clear();
    Quad bad=face(1,1,0,0);
    bad.v[1].v=std::numeric_limits<float>::quiet_NaN();
    auto all=c.measure(&bad,1);
    assert(all.size()==(w/64)*((h+63)/64));
    c.retain(all);
    c.resolve();
    c.release(all);
    if (all.size()>512) {
        assert(c.changed());
        assert(c.resolve()==0 && c.slots.size()==1);
    }
}

int main() {
    assert(!supported(65,8192) && !supported(32768,16384) && supported(16384,16384));
    subset(256,257,201);
    subset(1024,1552,1024);
    subset(2048,2048,2048);
    subset(32768,193,128);
    Cache c;
    c.start(8192,8192,8192);
    std::vector<Quad> forest(100000,face(.25f,.25f,.125f,.125f));
    auto ids=c.measure(forest.data(),unsigned(forest.size()));
    assert(ids.size()==18*18);
    c.retain(ids);
    c.resolve();
    assert(c.size()<7u*1024*1024 && c.visible()==325);
    std::printf("PASS %d texture addresses, 100000 panels use %zu bytes of 256 MiB\n",checked,c.size());
}
