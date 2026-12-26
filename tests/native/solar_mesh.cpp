// Validate the solid-angle proposal against actual ray / triangle
// intersections. The reference doesn't consult the patch lookup or the
// estimator's Newton method. This checks proposal quality, not film energy.
#include "../../native/water_height.cuh"
#include "../../native/water_mesh.h"
#include "../../native/solar_footprint.cuh"
#include <cstdio>
#include <cassert>
#include <algorithm>
#include <vector>

constexpr float IOR=1.3335f, radius=.00470106f, level=3.f;
const V up=vec(0,1,0);
struct Lake {
    std::vector<WaterPatch> patches;
    std::vector<WaterTop> top;
    std::vector<Quad> faces;
    std::vector<float> heights,xyz;
    WaterMeshBuild b{};
    WaveField field{};
    static constexpr int R=8, half=9, side=2*half;
    Lake() : top(WATER_LOOKUP*WATER_LOOKUP),faces(side*side*R*R),
             heights(side*side*(R+1)*(R+1)),xyz(faces.size()*12) {
        for(int z=-half;z<half;z++) for(int x=-half;x<half;x++) {
            patches.push_back({float(x),level,float(z),3,15});
            top[(z+WATER_LOOKUP/2)*WATER_LOOKUP+(x+WATER_LOOKUP/2)]={level,unsigned(patches.size())};
        }
        float camera[CAMERA_FLOATS]{};
        camera[C_FEATURES]=WATER_WAVES; camera[C_TIME]=73.12f;
        camera[C_WIND]=1.25f; camera[C_SPEED]=6.f; camera[C_SWELL]=1.5f;
        field=waterField(0,0,camera,{});
        b.cells=patches.data(); b.top=top.data(); b.faces=faces.data();
        b.heights=heights.data(); b.positions=xyz.data(); b.fine=unsigned(patches.size());
        b.rate=R; b.radius=24.f;
        for(unsigned i=0;i<heights.size();++i) heights[i]=waterMesh::sampleHeight(b,field,up*level,i);
        for(unsigned i=0;i<faces.size();++i) waterMesh::tessellate(b,i);
    }
    // Each iteration selects the triangle at the current xz, intersects
    // the ray with its plane, then checks the interval in grid units.
    int trace(V p,V dir,V& hit) const {
        if(fabsf(dir.y)<=.1f || (level-p.y)*dir.y<0.f) return -1;
        float t=(level-p.y)/dir.y;
        int last=-1;
        for(int it=0;it<10;it++) {
            hit=p+dir*t;
            float x=R*(hit.x+half),z=R*(hit.z+half);
            if(!(x>=0 && z>=0 && x<side*R && z<side*R)) return -1;
            int cell=(int(z)/R)*side+int(x)/R;
            int k=cell*R*R+(int(z)%R)*R+int(x)%R;
            int tri=x-int(x)>z-int(z);
            if(last==2*k+tri) return last;
            const auto& q=faces[k];
            V a=position(q.v[0]),n=cross3(position(q.v[tri+1])-a,position(q.v[tri+2])-a);
            t=dot3(a-p,n)/dot3(dir,n);
            last=2*k+tri;
        }
        return -1;
    }
    int emerge(V p,V s,V& air) const {
        V hit;
        const bool mirror=p.y>level;
        const int id=trace(p,mirror?-s:s,hit);
        if(id<0) return -1;
        if(mirror) {
            const auto& q=faces[id/2];
            const int tri=id%2;
            const V a=position(q.v[0]);
            const V n=unit(cross3(position(q.v[tri+1])-a,position(q.v[tri+2])-a));
            const V face=n.y>0.f?n:-n;
            if(dot3(s,face)<=0.f) return -1;
            const V m=waveFrame::normal(face,waterNormal(up,hit,73.12f,field));
            air=waveFrame::solve(-unit(s),face,m,1.f,IOR).reflected;
            return id;
        }
        auto e=solveInterface(unit(s),-waterNormal(up,hit,73.12f,field),IOR,1.f);
        if(e.fresnel>=1.f) return -1;
        air=e.refracted;
        return id;
    }
};
static void check(const Lake& lake,bool mirror) {
    std::printf("Testing %s\n",mirror?"reflection":"refraction");
    unsigned seed=890;
    int valid[2]{},centers[2]{},sun[2]{},differentials=0;
    std::vector<float> errors;
    for(int i=0;i<36000;++i) {
        const float y=.28f+.72f*random01(seed),t=2*PI*random01(seed),a=sqrtf(1-y*y);
        const V l=vec(a*cosf(t),y,a*sinf(t)),u=vec(-sinf(t),0,cosf(t)),v=cross3(l,u);
        const V flat=mirror?vec(-l.x,l.y,-l.z):-solveInterface(-l,up,1.f,IOR).refracted;
        const float h=(mirror?-1.f:1.f)*(.25f+2.f*random01(seed));
        const V p=vec(6*random01(seed)-3,level-h,6*random01(seed)-3);
        unsigned draw=hash32(i+3);
        for(int k=0;k<2;k++) {
            sunlight::Disk d{};
            if(!sunlight::project(d,p,h,flat,l,u,v,radius,mirror?sunlight::mirrorEta:1.f/IOR,73.12f,lake.field,0.f,k?lake.b:WaterMeshBuild{})) continue;
            ++valid[k];
            V air;
            const int index=lake.emerge(p,d.center,air);
            if(index>=0 && dot3(air-l,air-l)<radius*radius) ++centers[k];
            if(k && index>=0 && dot3(air-l,air-l)<1.e-9f) {
                constexpr float hstep=.11f;
                V x1,x2,y1,y2;
                if(lake.emerge(p,d.center+d.u*hstep,x1)==index &&
                   lake.emerge(p,d.center-d.u*hstep,x2)==index &&
                   lake.emerge(p,d.center+d.v*hstep,y1)==index &&
                   lake.emerge(p,d.center-d.v*hstep,y2)==index) {
                    V dx=x1-x2,dy=y1-y2;
                    const float scale=.5f*(dot3(dx,u)+dot3(dy,v));
                    V ex=dx/scale-u,ey=dy/scale-v;
                    const float error=sqrtf(dot3(ex,ex)+dot3(ey,ey));
                    assert(std::isfinite(error));
                    errors.push_back(error);
                    ++differentials;
                }
            }
            unsigned roll=draw;
            for(int j=0;j<5;++j) {
                V w=sunlight::sample(d,roll);
                if(lake.emerge(p,w,air)>=0 && dot3(air-l,air-l)<radius*radius) ++sun[k];
            }
        }
    }
    for(int k=0;k<2;++k)
        std::printf("%s valid %d/36000, center hits %d, sampled disk hits %d/180000 (%.3f)\n",
                    k?"mesh":"mean",valid[k],centers[k],sun[k],sun[k]/(5.*valid[k]));
    assert(differentials>10000);
    std::sort(errors.begin(),errors.end());
    const float p50=errors[errors.size()/2], p90=errors[errors.size()*9/10];
    std::printf("%d local derivatives, relative error p50 %.6f p90 %.6f\n",differentials,p50,p90);
    assert(valid[1]>15000 && centers[1]>.95*valid[1] && sun[1]>3.5*valid[1]);
    assert(p50<.004f && p90<.02f && centers[1]>centers[0] && sun[1]>sun[0]);
}

int main() {
    Lake lake;
    check(lake,false);
    check(lake,true);
    std::puts("PASS mesh-aware solar prediction and angular differentials");
}
