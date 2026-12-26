// Exercises the exact selection, window clipping and tessellation code
// with no CUDA driver. The test pool crosses a section edge and contains
// a dry island and a separate, elevated cell.
#include "../../native/water_height.cuh"
#include "../../native/water_mesh.h"
#include "../../native/solar_footprint.cuh"
#include <cstdio>
#include <cassert>
#include <map>

namespace wm=waterMesh;
constexpr unsigned material=0x8b831303;
static Quad square(int x,int z,float y,bool back=false) {
    const float u=float(x),v=float(z);
    Quad q={{{u,y,v},{u,y,v+1},{u+1,y,v+1},{u+1,y,v}},material};
    if(back) std::swap(q.v[1],q.v[3]);
    return q;
}
static void select() {
    auto slope=square(1,2,2); slope.v[1].y+=.2f;
    auto contact=square(1,3,2); contact.v[0].rgba=1u<<24;
    auto diagonal=square(1,4,2); std::swap(diagonal.v[1],diagonal.v[2]);
    auto offset=square(1,5,2); for(auto& v:offset.v) v.x+=.1f;
    auto invalid=square(1,6,2); invalid.v[3].y=NAN;
    auto pane=square(1,9,2); pane.material=1;
    auto other=square(1,10,2,true); other.material=3;
    std::vector<Quad> q={square(1,1,2,true),slope,contact,diagonal,offset,invalid,
        square(1,7,2),square(1,7,2),square(1,8,2),square(1,8,2,true),pane,
        square(1,10,2),other,square(1,11,2),square(1,12,INFINITY)};
    wm::Sheet sheet;
    sheet.collect(q.data(),unsigned(q.size()));
    assert(sheet.cells.size()==2 && sheet.original.size()==3);
    std::sort(sheet.original.begin(),sheet.original.end());
    assert((sheet.original==std::vector<unsigned>{8,9,13}));
    assert(sheet.twins.size()==1 && sheet.twins[0]==9);
    // One sloped top and two inset walls. Reverse winding, opposite
    // emission order and vertex rotations must identify the same front.
    for(bool east:{true,false}) for(float sign:{-1.f,1.f}) {
        float d=4.f+sign*.001f;
        Quad wall{{{d,5.6f,2},{d,5.1f,1},{d,5.f,1},{d,5.f,2}},material};
        if(!east) for(auto& v:wall.v) std::swap(v.x,v.z);
        if((sign<0.f)==east) std::swap(wall.v[1],wall.v[3]);
        for(auto face:{wall,slope}) {
            auto twin=face;
            std::swap(twin.v[1],twin.v[3]);
            for(int k=0;k<4;++k) {
                std::rotate(twin.v,twin.v+1,twin.v+4);
                Quad pair[]={twin,face};
                sheet.collect(pair,2);
                assert(sheet.twins.size()==1 && sheet.twins[0]==0);
                assert(sheet.original.empty() && sheet.cells.empty());
            }
            twin.v[0].rgba=1u<<24;
            Quad ambiguous[]={twin,face};
            sheet.collect(ambiguous,2);
            assert(sheet.twins.empty());
        }
    }
    auto up=square(4,5,3),reverse=square(4,5,3,true);
    up.material=0x3f76e403; reverse.material=0x7eecff03;
    for(bool first:{true,false}) {
        Quad pair[]={first?up:reverse,first?reverse:up};
        sheet.collect(pair,2);
        assert(sheet.twins.size()==1 && sheet.twins[0]==unsigned(first));
        assert(sheet.cells.size()==1 && sheet.cells[0].material==up.material);
    }
}
static wm::Layout pool(int level) {
    wm::Layout layout(wm::Window::around(16,7.4,8,level));
    for(int sx=0;sx<=2;++sx) {
        assert(layout.window.covers(sx,0,0));
        std::vector<Quad> q;
        for(int x=0;x<16;++x) for(int z=0;z<16;++z) {
            if(sx==1 && x==3 && z==9) continue;
            q.push_back(square(x,z,6.887f));
            q.push_back(square(x,z,6.887f,true));
        }
        if(!sx) q.push_back(square(12,2,8.f));
        wm::Sheet sheet;
        sheet.collect(q.data(),unsigned(q.size()));
        layout.append(sheet,sx,0,0);
    }
    layout.finish();
    return layout;
}
struct Build {
    wm::Layout layout;
    std::vector<float> values,vertices;
    std::vector<Quad> faces;
    WaterMeshBuild b{};
    Build(int quality) : layout(pool(quality)),values(layout.samples()),vertices(12*layout.quads()),faces(layout.quads()) {
        b.cells=layout.cells.data(); b.fine=layout.fine;
        b.heights=values.data(); b.positions=vertices.data(); b.faces=faces.data();
        b.rate=layout.window.rate(); b.radius=layout.window.radius();
    }
    void run(float t,float origin=0.f) {
        float c[CAMERA_FLOATS]{};
        c[C_FEATURES]=WATER_WAVES; c[C_TIME]=t; c[C_WIND]=.8f; c[C_SPEED]=9.f; c[C_SWELL]=2;
        const auto waves=waterField(29e6+origin,-28e6-origin,c,{});
        b.offsetX=16-origin; b.offsetZ=8+origin;
        for(unsigned i=0;i<values.size();i++)
            values[i]=wm::sampleHeight(b,waves,vec(b.offsetX,7.4f,b.offsetZ),i);
        for(unsigned i=0;i<faces.size();i++) wm::tessellate(b,i);
    }
    void check() {
        float camera[CAMERA_FLOATS]{};
        camera[C_FEATURES]=WATER_WAVES; camera[C_TIME]=102.25f;
        camera[C_WIND]=.8f; camera[C_SPEED]=9.f; camera[C_SWELL]=2;
        const auto field=waterField(29e6,-28e6,camera,{});
        using Key=std::tuple<int,int,int>;
        double area=0,rms=0;
        std::map<Key,float> seen;
        const auto top=layout.lookup();
        auto map=b;
        map.top=top.data();
        assert(sunlight::surface(map,vec(b.offsetX+3.2f,0,b.offsetZ+1.1f),6.887f).y==6.887f);
        assert(sunlight::surface(map,vec(2000,0,-1000),3.f).y==3.f);
        unsigned pins=0,seam=0;
        float maximum=0;
        for(unsigned i=0;i<faces.size();i++) {
            const auto& face=faces[i];
            assert(face.material==material);
            const V a=position(face.v[0]),b1=position(face.v[1]),c=position(face.v[2]),d=position(face.v[3]);
            const float projected=cross3(b1-a,c-a).y+cross3(c-a,d-a).y;
            assert(projected>0.f);
            for(unsigned tri=0;tri<2;++tri) {
                const float expected=face.v[0].y*.25f+face.v[tri+1].y*.5f+face.v[tri+2].y*.25f;
                const float old=wm::previousHeight(b,2*i+tri,.5f,.25f,face.v[0].y);
                assert(std::abs(old-expected)<2.e-6f);
                if(i<layout.fine*b.rate*b.rate) {
                    const V u=position(face.v[tri+1]), v=position(face.v[tri+2]);
                    const V point=a*.25f+u*.5f+v*.25f;
                    auto sample=sunlight::surface(map,point+vec(b.offsetX,0,b.offsetZ),point.y>7.5f?8.f:6.887f);
                    // The lower of two stacked storeys is deliberately omitted from the proposal.
                    if(point.y<7.5f && (point.x>=-4 && point.x< -3 && point.z>=-6 && point.z< -5)) {
                        assert(sample.y==6.887f && sample.x==0.f && sample.z==0.f);
                    } else {
                        const V g=cross3(u-a,v-a);
                        assert(std::abs(sample.y-expected)<2.e-6f);
                        assert(std::abs(g.x/g.y+sample.x)<1.e-6f && std::abs(g.z/g.y+sample.z)<1.e-6f);
                    }
                }
            }
            area+=projected*.5;
            if(i<layout.fine*b.rate*b.rate && (i%7)==0) {
                auto cell=b;
                cell.cells+=i/(b.rate*b.rate);
                const V mid=(i%2?b1:d)*.3f+a*.5f+c*.2f;
                if(fabsf(mid.x)<1.5f && fabsf(mid.z)<1.5f) {
                    const V eye=mid+vec(cell.offsetX,0,cell.offsetZ);
                    assert(std::abs(wm::levelAt(cell,field,eye)-eye.y)<2.e-6f);
                }
            }
            for(unsigned j=0;j<4;j++) {
                const auto& v=face.v[j];
                assert(!std::memcmp(&v,vertices.data()+12*i+3*j,3*sizeof(float)));
                const bool upper=v.y>7.5f;
                const float y=upper?8.f:6.887f;
                const auto [it,added]=seen.emplace(Key{int(v.x*16),int(v.z*16),upper},v.y);
                assert(added || it->second==v.y);
                if(v.x==0 && v.y!=y) ++seam;
                if(upper || (v.x>=3.f && v.x<=4.f && v.z>=1.f && v.z<=2.f) ||
                   v.x==-16 || v.x==32 || v.z==-8 || v.z==8) {
                    assert(v.y==y);
                    pins++;
                }
                const float d=v.y-y;
                maximum=std::max(maximum,std::abs(d));
                rms+=d*d;
            }
        }
        rms=std::sqrt(rms/(4*faces.size()));
        assert(area==768 && pins>100 && seam>20 && maximum<=.11001f && rms>.01);
        std::printf("rate=%u fine=%u quads=%zu area=%.2f unique=%zu pins=%u rms=%.6f peak=%.6f\n",
                    b.rate,b.fine,faces.size(),area,seen.size(),pins,rms,maximum);
    }
};
int main() {
    select();
    for(int level:{1,2}) {
        Build mesh(level);
        mesh.run(102.25f);
        mesh.check();
        auto first=mesh.values;
        mesh.run(105.7f);
        assert(mesh.values!=first);
        mesh.run(102.25f);
        assert(mesh.values==first);
        mesh.run(102.25f,1024);
        float error=0;
        for(size_t i=0;i<first.size();i++) error=std::max(error,std::abs(first[i]-mesh.values[i]));
        std::printf("rate=%u rebase error %.8f\n",mesh.b.rate,error);
        assert(error<.0001f);
    }
    std::puts("PASS closed water edges, area, clipping, floating origin and replay");
}
