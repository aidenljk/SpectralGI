#include "../../native/torch_profile.h"
#include "../../native/emitter_profile.h"
#include <cassert>
#include <cmath>
#include <cstdio>

namespace {
struct Moments {
    double m[4][6]{};
    void add(unsigned label,double x,double y,double w) {
        const double values[]={1,x,y,x*x,x*y,y*y};
        for(int k=0;k<6;++k) m[label][k]+=values[k]*w;
    }
};
void check(wick::Head h) {
    const auto p=wick::partition(h.kind);
    const double bounds[]={0,p.top,1};
    // Integrate the density times spatial moments independently of
    // the camera quadrature, splitting at each chromaticity boundary.
    const double z[]={-.8611363116,-.3399810436,.3399810436,.8611363116};
    const double w[]={.3478548451,.6521451549,.6521451549,.3478548451};
    Moments face,camera;
    for(int row=0;row<2;++row) for(int col=0;col<2;++col) {
        const double split=row?p.leftBase:p.leftTop;
        const double y0=bounds[row],dy=bounds[row+1]-y0;
        const double x0=col?split:0,dx=col?1-split:split;
        for(int j=0;j<4;++j) for(int i=0;i<4;++i) {
            const double x=x0*2+dx*(1+z[i])-1,y=y0*2+dy*(1+z[j])-1;
            const auto s=wick::sample(h,float(x),float(y));
            assert(s.label==unsigned((row>0)*2+col) && s.gain>=0);
            face.add(s.label,x,y,dx*dy*w[i]*w[j]*s.gain*.25);
        }
    }
    for(int i=0;i<16;++i) {
        const auto p=wick::node(h,i);
        assert(std::abs(p.x)<1 && std::abs(p.y)<1);
        const float seam=h.side?1.f:0.f;
        assert(std::abs(std::abs(p.x-p.y)-seam)>.03f && std::abs(std::abs(p.x+p.y)-seam)>.03f);
        const auto s=wick::sample(h,p.x,p.y);
        assert(s.label==unsigned(i&3));
        camera.add(i&3,p.x,p.y,1./16);
    }
    for(int i=0;i<4;++i) {
        assert(std::abs(face.m[i][0]-.25)<1.e-6);
        for(int j=0;j<6;++j) assert(std::abs(face.m[i][j]-camera.m[i][j])<1.e-6);
    }
    // The distribution preserves the centre of light of the masked
    // stock texels as well as total flux. These are luminance fractions.
    const double blue[]={.260380665,.014757124,.321573806,.403288405};
    const double gold[]={.229754478,.133549202,.310209439,.326486881};
    const auto weights=h.kind==wick::soul?blue:gold;
    for(int axis=0;axis<2;++axis) {
        double error=0;
        for(int i=0;i<4;++i) {
            const double original=(i&(1<<axis))?.5:-.5;
            error+=weights[i]*(4*camera.m[i][axis+1]-original);
        }
        assert(std::abs(error)<1.e-6);
    }
}
void crop(wick::Head h,bool swap,float su,float sv) {
    Emitter e{};
    e.edgeU.w=(h.x-.5f*(swap?sv:su))/128;
    e.edgeV.w=(h.y-.5f*(swap?su:sv))/64;
    e.uv=swap?F4{0,su/64,sv/128,0}:F4{su/128,0,0,sv/64};
    for(int i=0;i<16;++i) {
        float a=.5f,b=.5f;
        const float w=wick::project(h,e,128,64,i,a,b);
        assert(a>0 && a<1 && b>0 && b<1 && std::abs(w*std::abs(su*sv)-4)<1.e-6);
        const auto p=wick::node(h,i);
        assert(std::abs((e.edgeU.w+a*e.uv.x+b*e.uv.z)*128-h.x-p.x)<3.e-6);
        assert(std::abs((e.edgeV.w+a*e.uv.y+b*e.uv.w)*64-h.y-p.y)<3.e-6);
    }
}
}
static void slanted() {
    using namespace sgi::lightProfile;
    Emitter e{};
    e.info={32,9,0,1};
    e.corner={0,0,0,1};
    e.edgeU={0,-1,0,0}; e.edgeV={0,0,1,0};
    e.uv={0,1,1,0}; e.uv2={1,1,0,0};
    e.diag={0,-1.00003051758f,1,.5f};
    const Bounds uv{0,0,1,1},head{7.f/16,6.f/16,9.f/16,8.f/16};
    const Atlas atlas{16,16,16,nullptr,nullptr};
    assert(!compact(e,head));
    float a=0,b=0;
    const wick::Head h{8,7,wick::warm,true};
    assert(wick::project(h,e,16,16,0,a,b)==0);
    cameraHead(e,atlas,uv,{7.f/16,6.f/16,9.f/16,9.f/16});
    assert(e.uv2.w==0);
    cameraHead(e,atlas,uv,head);
    assert(e.uv2.w==wick::cameraOnly && e.uv2.z==0 && e.corner.w==1);
    for(int i=0;i<16;++i) {
        const float scale=wick::project(h,e,16,16,i,a,b);
        assert(scale==1.f/64 && a>6.f/16 && a<8.f/16 && b>7.f/16 && b<9.f/16);
    }
}
int main() {
    slanted();
    for(int j=0;j<4;++j) {
        wick::Head h{31,19,(j&1)?wick::soul:wick::warm,(j&2)!=0};
        check(h);
        for(int i=0;i<8;++i) crop(h,i&4,i&1?2.f:-2.008f,i&2?2.f:-2.012f);
    }
    const unsigned m=lamp::Torch|lamp::Cutout;
    assert(wick::candidate(m,32) && wick::candidate(m,20));
    assert(!wick::candidate(m,8) && !wick::candidate(m|lamp::Authored,32));
    assert(!wick::candidate(lamp::Uniform,32) && !wick::candidate(lamp::Cutout,32));
    std::puts("Stock torch chromaticity, power, camera moments and UV coverage passed");
}
