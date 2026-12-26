#include "../../native/atmosphere/catalogue.h"
#include "../../native/dome.cuh"
#include "../../native/atmosphere/stars.cuh"
#include <cassert>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <iterator>

using namespace stellar;
static StarMap identity(const Catalog& catalog) {
    return {catalog.cells.data(),catalog.entries.data(),{1,0,0,0},{0,1,0,0},{0,0,1,0},1,false};
}
static void support(const StarMap& map,const StarEntry& s) {
    const V q=color3(s.direction);
    const V u=unit(cross3(q,fabsf(q.z)<.8f?vec(0,0,1):vec(1,0,0))),v=cross3(q,u);
    for(int k=-1;k<16;k++) {
        const float a=k*(PI/8);
        const V d=k<0?q:unit(q+(u*cosf(a)+v*sinf(a))*(STAR_RADIUS*.999f));
        bool found=false;
        observe(map,d,.04f,[&](const StarEntry& p,float w) {
            if(!std::memcmp(&p,&s,sizeof(s))) {
                assert(w>0.f);
                found=true;
            }
        });
        assert(found);
    }
}
static void isolated() {
    struct Row { char magic[4]; unsigned fields[3]; F4 entry; };
    Row data{{'S','G','S','T'},{1,1,0},{0,0,1,.3f}};
    auto load=[&] { return parse(reinterpret_cast<const char*>(&data),sizeof(data)); };
    for(float dec:{-.5f*PI,-1.569f,-.01f,0.f,.31f,1.57f,.5f*PI}) {
        data.entry.y=dec;
        const auto catalogue=load();
        const auto map=identity(catalogue);
        support(map,catalogue.entries.front());
    }
    data.entry.y=0;
    const auto catalogue=load();
    auto map=identity(catalogue);
    const StarEntry s=catalogue.entries.front();
    for(float pixel:{0.f,.0008f,.0018f,.008f}) {
        double sum=0;
        constexpr int steps=32768;
        for(int i=0;i<steps;i++) {
            const float u=(i+.5f)*(STAR_RADIUS*STAR_RADIUS/steps);
            const V d=vec(1.f-.5f*u,sqrtf(u*(1.f-.25f*u)),0);
            observe(map,d,pixel,[&](const StarEntry&,float w) {sum+=w;});
        }
        sum*=PI*STAR_RADIUS*STAR_RADIUS/steps;
        std::printf("pixel %.7g normalized integrated flux %.9g\n",pixel,sum);
        assert(std::abs(sum-1)<.00003);
    }
    const auto dim=entry(0,0,6,.3f);
    assert(std::abs(s.radiance.y/dim.radiance.y-100)<.0001f);
    data.entry.z=-25;
    try { load(); assert(false); } catch(const std::invalid_argument&) {}
    data.fields[1]=100;
    try { load(); assert(false); } catch(const std::invalid_argument&) {}
}
static void diffuseSky(const std::filesystem::path& path,const Catalog& catalog) {
    std::ifstream f(path,std::ios::binary);
    assert(f);
    std::vector<char> bytes(std::istreambuf_iterator<char>(f),{});
    const auto grid=stellar::diffuse(bytes.data(),bytes.size());
    assert(grid.size()==GALAXY_WIDTH*GALAXY_HEIGHT);
    try { stellar::diffuse(bytes.data(),bytes.size()-1); assert(false); } catch(const std::invalid_argument&) {}
    bytes[4]^=1;
    try { stellar::diffuse(bytes.data(),bytes.size()); assert(false); } catch(const std::invalid_argument&) {}
    double flux=0,solid=0,points=0;
    for(int y=0;y<GALAXY_HEIGHT;y++) {
        const double area=std::sin((y+.5)*PI/GALAXY_HEIGHT);
        for(int x=0;x<GALAXY_WIDTH;x++) {
            const auto c=diffuseCell(grid[x+y*GALAXY_WIDTH]);
            flux+=area*luminance(c);
            solid+=area;
        }
    }
    // The magnitude zero point is defined in observer Y. The equal
    // energy RGB display matrix uses a different white adaptation.
    for(const auto& star:catalog.unique) {
        double y=0;
        for(int nm=360;nm<=830;++nm)
            y+=cieXYZ(nm).y*graphics::thermal(nm,star.direction.w);
        points+=y*star.radiance.w/CIE_Y_INTEGRAL;
    }
    const double diffuse=flux/solid,resolved=points/(4*PI*S10);
    std::printf("Mean stellar light %.5f diffuse + %.5f resolved S10\n",diffuse,resolved);
    assert(std::abs(diffuse-76.6)<.02 && std::abs(resolved+diffuse-100)<.12);

    // Aim the zenith at the requested equatorial coordinates. No
    // air extinction or horizon fade is present there.
    auto at=[&](float ra,float dec) {
        StarMap m{};
        m.galaxy=grid.data();
        ra*=PI/180.f;
        dec*=PI/180.f;
        const V up=vec(0,1,0);
        m.hour0=four(up*(cosf(dec)*cosf(ra)),0);
        m.hour6=four(up*(cosf(dec)*sinf(ra)),0);
        m.north=four(up*sinf(dec),0);
        return luminance(galaxy(m,up))/S10;
    };
    // Galactic centre brighter than the galactic pole. The integrated
    // background in the direction of Arcturus must exclude its peak.
    const float pole=at(192.86f,27.13f),centre=at(266.4f,-28.94f),arc=at(213.9f,19.18f);
    std::printf("Centre %.3f pole %.3f Arcturus %.3f S10\n",centre,pole,arc);
    assert(centre>12*pole && pole>3 && arc<30);
    for(float dec:{-89.f,-56.f,0.f,81.f}) assert(fabsf(at(180,dec)-at(-180,dec))<.07f);
    for(float dec:{-90.f,90.f}) assert(fabsf(at(67,dec)-at(205,dec))<.01f);
    const V zenith=vec(0,1,0);
    const float low=luminance(nightBackground(zenith,vec(0,-1,0)));
    const float high=luminance(nightBackground(zenith,vec(0,-.5f,.8660254f)));
    assert(low>high && low<.00013f && high>.00009f);
}

int main() {
    isolated();
    const auto path=std::filesystem::path(__FILE__).parent_path()/"../../src/main/resources/assets/spectralgi/hyg.bin";
    std::ifstream f(path,std::ios::binary);
    assert(f);
    std::vector<char> bytes(std::istreambuf_iterator<char>(f),{});
    assert(bytes.size()==16+8920*16);
    const auto catalog=parse(bytes.data(),bytes.size());
    diffuseSky(path.parent_path()/"galaxy.bin",catalog);
    const auto map=identity(catalog);
    unsigned peak=0;
    for(unsigned i=0;i<STAR_COLS*STAR_ROWS;++i)
        peak=std::max(peak,map.ranges[i+1]-map.ranges[i]);
    for(int i=0;i<8920;i++) {
        F4 record;
        std::memcpy(&record,bytes.data()+16+i*16,16);
        support(map,source(record).star);
    }
    std::printf("8920 stars, %zu records, largest cell %u, %zu bytes\n",
            catalog.entries.size(),peak,catalog.cells.size()*4+catalog.entries.size()*sizeof(StarEntry));
    assert(peak<64 && catalog.entries.size()<90000);
    for(int j=0;j<50;j++) {
        const V s=unit(vec(j-25,-8,3));
        const auto x=orientation(s,1,0);
        const V a=color3(x.hour0),b=color3(x.hour6),p=color3(x.north);
        assert(dot3(cross3(a,b),p)>.99999f && std::abs(dot3(a,b))<.00001f);
    }
    std::puts("PASS catalogue support, orientation and normalization");
}
