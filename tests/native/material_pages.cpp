#include "../../native/material_pages.h"
#include <cassert>
#include <cstdio>
#include <random>

using namespace materialPage;
int main() {
    std::mt19937 noise(88344);
    for (unsigned width : {31u,128u,256u,1024u,4096u}) for (unsigned h : {17u,256u,259u,512u})
        for (unsigned extra : {0u,3u,32u}) for (int kind=0;kind<4;++kind) {
            std::vector<unsigned> expected(size_t(width)*(h+extra),0xffff8080u);
            for (unsigned i=0;i<width*h;++i) {
                unsigned x=i%width,y=i/width;
                expected[i]=kind==0 ? 0x00000a28u : kind==1 ? noise() :
                            kind==2 ? ((x%64)<<20)^(y%64)^0xff0080e7u : i%60000==11 ? 0x04fd2b8au : 0u;
            }
            std::vector<unsigned char> src(width*h*4+1);
            std::memcpy(src.data()+1,expected.data(),src.size()-1);
            Plane plane=Plane::build(src.data()+1,width,h,extra,0xffff8080u,true);
            if (width>=256 && h>=256 && kind!=1) assert(plane.shift && plane.bytes()<expected.size()*2);
            if (width==31 || expected.size()<65536 || (kind==1 && h>=256)) assert(!plane.shift);
            assert(plane.bytes()<=expected.size()*4);
            for (unsigned i=0;i<expected.size();++i) {
                assert(plane.at(i)==expected[i]);
                unsigned layout=plane.shift ? (plane.shift<<2)|2u : 0;
                assert(read(plane.words.data(),i,layout,2)==expected[i]);
                assert(read(expected.data(),i,layout,1)==expected[i]);
            }
            std::vector<unsigned char> out(expected.size()*4+2,17);
            plane.copy(out.data()+1,width,h);
            assert(!std::memcmp(out.data()+1,expected.data(),width*h*4));
            assert(out.front()==17 && out[1+width*h*4]==17);
            plane.copy(out.data()+1,width,h+extra);
            assert(!std::memcmp(out.data()+1,expected.data(),expected.size()*4));
            assert(out.back()==17);
        }
    for (unsigned h : {512u,513u,521u,527u}) for (unsigned extra : {0u,1u,5u,16u,31u,71u}) {
        constexpr unsigned w=512u;
        std::vector<unsigned> page(256);
        for (unsigned i=0;i<256;++i) page[i]=noise();
        Slabs slabs;
        slabs.data.push_back(reinterpret_cast<const unsigned char*>(page.data()));
        slabs.pages=1;
        slabs.ids.resize((w/16)*((h+15)/16),0);
        auto plane=Plane::assemble(slabs,w,h,extra,0x00000a28u,true);
        assert(plane.shift && plane.bytes()<size_t(w)*h);
        for (unsigned y=0;y<h+extra;++y) for (unsigned x=0;x<w;++x)
            assert(plane.at(y*w+x)==(y>=h?0x00000a28u:page[(y%16)*16+x%16]));
    }
    for (bool packed:{false,true}) {
        constexpr unsigned w=2048,h=256,extra=2048,y=h+512,side=1024;
        std::vector<unsigned> data(w*h,0x00000a28u),pixels(side*side);
        auto plane=Plane::build(reinterpret_cast<const unsigned char*>(data.data()),w,h,extra,
                                0xffff8080u,packed);
        assert(bool(plane.shift)==packed);
        const auto bytes=plane.bytes();
        for (int pass=0;pass<8;pass++) {
            const unsigned size=pass%2?side:512;
            std::generate(pixels.begin(),pixels.end(),noise);
            if(pass<2) plane.own(w,h+extra,512,y,size);
            assert(plane.at(10)==data[10] && plane.at(y*w-1)==0xffff8080u);
            assert(plane.at(y*w+511)==0xffff8080u);
            if(pass<2) plane.writeOwned(w,512,y,size,reinterpret_cast<const unsigned char*>(pixels.data()));
            else for(unsigned a=0;a<size;a+=128) {
                plane.ownRows(w,h+extra,512,y+a,size,128);
                plane.writeRows(w,512,y+a,size,128,reinterpret_cast<const unsigned char*>(pixels.data()+a*size));
            }
            assert(plane.bytes()<=bytes+(packed?side*side*4:0));
            for(unsigned j=0;j<size;j++) for(unsigned i=0;i<size;i++)
                assert(plane.at((y+j)*w+512+i)==pixels[size*j+i]);
        }
        try { plane.own(w,h+extra,w-16,y,side); assert(false); }
        catch (const std::invalid_argument&) {}
        try { plane.ownRows(w,h+extra,0,h+extra-64,side,128); assert(false); }
        catch (const std::invalid_argument&) {}
    }
    // Append across the boundary between the committed prefix and the
    // detail tail. A fallback allocation must preserve each texel.
    for(size_t prefix:{101u,65535u,65536u}) {
        Words a;
        a.initialize(prefix,32u*65536);
        unsigned* stable=a.data();
        a[prefix-1]=1024;
        for(unsigned i=0;i<32;i++) {
            a.resize(prefix+(i+1)*65536);
            assert(a.data()==stable && a[prefix-1]==1024);
            a[prefix+i*65536]=i+1;
        }
        auto moved=std::move(a);
        moved.reserve(moved.size()+65536);
        assert(moved[prefix-1]==1024);
        for(unsigned i=0;i<32;i++) assert(moved[prefix+i*65536]==i+1);
        try { moved.initialize(32,0); assert(false); } catch(const std::logic_error&) {}
    }
    std::puts("PASS material map pages, padded entities, detail slot reuse, unaligned sources and odd edges");
}
