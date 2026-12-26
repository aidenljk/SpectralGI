// Reconstruct an exposed sheet across three section seams. The same
// profile is used by the camera walk, the surface mesh and light paths.
#include "../../native/optics.cuh"
#include "../../native/surface_grid.h"
#include <algorithm>
#include <cassert>
#include <cstdio>
#include <cstring>

using namespace weather;
static Quad top(float x,float y,float z) {
    return {{{x,y,z},{x,y,z+1},{x+1,y,z+1},{x+1,y,z}},3};
}
static Quad wall(float z,float y) {
    return {{{.001f,y+1,z+1},{.001f,y+1,z},{.001f,y,z},{.001f,y,z+1}},3};
}
static SurfaceAtlas model(int mode,int shift=0) {
    SurfaceAtlas result;
    result.begin(shift,shift,32);
    for(int vz=0;vz<=1;++vz) {
        SurfaceTile pool,source,lower;
        for(int z=0;z<16;++z) {
            for(int x=0;x<16;++x) if(mode!=3)
                pool.add(top(float(x),12.f,float(z)));
            if(z+vz*16<12 || z+vz*16>=21) continue;
            source.add(top(0,4,float(z)));
            for(int y=12;y<20;++y) {
                if(mode==1 && y==14) continue;
                auto q=wall(float(z),float(y%16));
                if(mode==2) q.v[0].rgba=1u<<24;
                auto& tile=y>=16?source:lower;
                tile.add(q);
                if(mode!=2) { std::swap(q.v[1],q.v[3]); tile.add(q); }
            }
        }
        const int s=shift/16;
        result.merge(s+1,1,s+vz,source);
        result.merge(s,0,s+vz,pool);
        result.merge(s+1,0,s+vz,lower);
    }
    result.finish();
    return result;
}
static WaveField field(SurfaceAtlas& atlas,float clock,float origin=0.f) {
    const double offset=atlas.x+double(origin);
    float c[CAMERA_FLOATS]{};
    c[C_TIME]=clock; c[C_FEATURES]=WATER_WAVES|WATER_CASCADES;
    auto f=waterField(offset,offset,c,atlas.view(offset,offset,atlas.data.data()));
    f.falls=atlas.falls.view();
    return f;
}
static float dist(V a,V b) { return sqrtf(dot3(a-b,a-b)); }
static float height(V p,const WaveField& f) {
    Slopes unused{};
    return cascade::impact<false,true>(unused,p,f,cascade::range(p,f),128);
}
static float foam(V p,V n,const WaveField& f) {
    return cascade::bubbles(p,n,f,cascade::range(p,f));
}
int main() {
    for(int i=1;i<4;++i) {
        auto isolated=model(i);
        assert(isolated.falls.sheets.empty() && isolated.falls.bins.empty());
    }
    auto atlas=model(0),far=model(0,29999936);
    assert(atlas.falls.sheets.size()==1 && atlas.falls.bins.size()>1);
    const auto& s=atlas.falls.sheets.front();
    assert(s.start==12 && s.end==21 && s.axis==-1 && s.pool==12 && s.crest==20 && s.edge==16);
    auto a=field(atlas,23.25f),b=field(far,23.25f,16.f),next=field(atlas,23.31f);
    const V side=vec(-1,0,0),up=vec(0,1,0);
    double norm=0,trace=0,sheet=0,edge=0,motion=0,energy=0,maxJac=0,maxSlope=0;
    double jacError=0,jacNorm=0,jacMax=0;
    constexpr int N=12000;
    for(float x:{0.f,.02f,.47f,1.4f}) for(float y:{.005f,.12f,.6f,3.f}) {
        const float a=cascade::bubbleCover(x),b=cascade::bubbleCover(y);
        assert(std::abs(a+(1.f-a)*b-cascade::bubbleCover(x+y))<2.e-7f);
    }
    unsigned seed=321412u;
    for(int i=0;i<N;++i) {
        V p=vec(16.001f,12+.01f+7.98f*random01(seed),12+9*random01(seed));
        auto n=waterNormal(side,p,a.clock,a);
        assert(dot3(n,side)>.67f && std::abs(dot3(n,n)-1.f)<.00001f);
        assert(dist(n,-waterNormal(-side,p,a.clock,a))<1.e-6f);
        norm=std::max(norm,double(dist(n,waterNormal(side,p-vec(16,0,16),b.clock,b))));
        trace+=dist(n,waterNormal(side,p,next.clock,next));
        if(i%8==0) {
            V x,y,z;
            const V m=waveNormal<true>(side,p,a.clock,a,x,y,z);
            assert(dist(m,n)<1.e-6f && dot3(x,x)==0.f);
            for(int axis=0;axis<2;++axis) {
                constexpr float eps=1.f/2048;
                const V delta=axis?vec(0,eps,0):vec(0,0,eps),dm=axis?y:z;
                const V numeric=(waterNormal(side,p+delta,a.clock,a)-waterNormal(side,p-delta,a.clock,a))*(.5f/eps);
                const double error=dist(dm,numeric);
                jacError+=error*error;
                jacNorm+=dot3(dm,dm);
                jacMax=std::max(jacMax,error);
            }
        }
        const float cover=foam(p,side,a);
        assert(cover>=0.f && cover<1.f);
        sheet+=cover;
        assert(foam(p,side,a)==foam(p,-side,a));
        p.x=15.98f-3.84f*random01(seed); p.y=12.f;
        energy+=std::abs(height(p,a));
        motion+=std::abs(height(p,a)-height(p,next));
        if(p.x>15.5f) edge+=foam(p,up,a);
        if(p.x<13.15f) assert(foam(p,up,a)==0);
        if(i%8) continue;
        Slopes gradient{};
        cascade::impact<true,false>(gradient,p,a,cascade::range(p,a),0.f);
        V x,z;
        waterNormalD(up,p,a.clock,a,x,z);
        constexpr float eps=1.f/1024;
        for(int axis=0;axis<2;++axis) {
            const V delta=axis==0?vec(eps,0,0):vec(0,0,eps);
            const float dh=(height(p+delta,a)-height(p-delta,a))/(2*eps);
            maxSlope=std::max(maxSlope,double(std::abs(dh-(axis?gradient.z:gradient.x))));
            const V d=(waterNormal(up,p+delta,a.clock,a)-waterNormal(up,p-delta,a.clock,a))*(.5f/eps);
            maxJac=std::max(maxJac,double(dist(d,axis?z:x)));
        }
    }
    std::printf("vertical Jacobian rel %.8f max %.8f\n",std::sqrt(jacError/jacNorm),jacMax);
    std::printf("sheet %.5f, impact %.5f, temporal %.6f, wave %.7f, change %.7f, rebase %.7g\n",
        sheet/N,edge/N,trace/N,energy/N,motion/N,norm);
    std::printf("max slope error %.8f, max Jacobian error %.8f\n",maxSlope,maxJac);
    std::fflush(stdout);
    assert(jacNorm>0 && jacError<jacNorm*1.e-4);
    assert(norm<.0005 && trace/N>.07 && sheet/N>.025 && sheet/N<.43 && edge/N>.03);
    assert(energy/N>.001 && motion/N>.0005 && maxSlope<.002 && maxJac<.022);
    // A one-block weir splits the two halves of the pool.
    for(int j=0;j<32;++j) atlas.data[j*32+14].water=empty;
    assert(height(vec(13.88f,12,17),a)==0 && foam(vec(13.88f,12,17),up,a)==0);
    assert(height(vec(16.5f,12,17),a)==0);
    for(float h:{.01f,.7f,2.f,8.f,42.f}) {
        float t=cascade::travel(h);
        assert(std::abs(h-(cascade::launchSpeed*t+.5f*cascade::gravity*t*t))<1.e-5f);
    }
    std::puts("PASS waterfall continuity, reciprocity, masking, advection and impact derivatives");
}
