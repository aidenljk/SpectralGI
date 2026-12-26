// Forward and adjoint thin-lens mappings with a non-square gate,
// rotated camera, shifted film and squeezed, polygonal pupils.
#include "../../native/optics.cuh"
static Params params{};
static OfflineParams settings{};
#define OFF settings
#include "../../native/transport/film.cuh"
#include <cassert>
#include <cstdio>

struct Stream {
    unsigned seed=310017, count=0;
    float next() { ++count; return random01(seed); }
};
using namespace bidir;

static void aperture(int n) {
    constexpr int N=1<<19;
    Stream rng;
    OFF.lens={.25f,.052f,.024f,.391f,n};
    double sx=0, sy=0, xx=0, yy=0, xy=0;
    const double h=n?PI/n:0., r=std::cos(h);
    for(int i=0;i<N;++i) {
        auto a=samplePupil(rng);
        const double x=a.x/OFF.lens.radiusX, y=a.y/OFF.lens.radiusY;
        sx+=x; sy+=y; xx+=x*x; yy+=y*y; xy+=x*y;
        if(n) {
            double theta=std::remainder(std::atan2(y,x)-OFF.lens.rotation-h,2*h);
            assert(std::hypot(x,y)*std::cos(theta)<=r+2.e-6);
        } else assert(std::hypot(x,y)<1.000001);
    }
    assert(rng.count==2*N);
    const double q=n?(2+std::cos(2*h))/12.:.25;
    assert(std::hypot(sx/N,sy/N)<.002);
    assert(std::abs(xx/N-q)<.001 && std::abs(yy/N-q)<.001 && std::abs(xy/N)<.001);
    std::printf("%2d blades second moments %.6f %.6f, theory %.6f\n",n,xx/N,yy/N,q);
}

static void mapping(int n) {
    const float c[]={-2,3.5f,1,.6f,0,.8f,.8f,0,-.6f,0,1,0,.33f,1.95f};
    std::copy(c,c+14,params.camera);
    params.width=191; params.height=83;
    OFF.lens={.8f,.088f,.046f,.25f,n};
    OFF.filterRadius=1.25f;
    OFF.filmShift[0]=.32f; OFF.filmShift[1]=-.26f;
    Camera cam;
    cam.init();
    Stream rng;
    for(int i=0;i<10000;++i) {
        const auto a=samplePupil(rng);
        const float x=1.f+rng.next()*(cam.W-2), y=1.f+rng.next()*(cam.H-2);
        const auto b=primaryRay(a,x,y), p=primaryRay({},x,y);
        const float cosine=dot3(b.direction,cam.fwd);
        assert(cosine>0);
        for(float z:{.25f,1.25f,11.f,1000.f}) {
            const V q=b.origin+b.direction*(z/cosine);
            float u,v;
            assert(cam.raster(q,u,v,a));
            assert(std::abs(x-u)<.00055f && std::abs(y-v)<.00055f);
            if(z==1.25f) {
                const V focus=p.origin+p.direction*(z/dot3(p.direction,cam.fwd));
                assert(dot3(q-focus,q-focus)<1e-11f);
            }
        }
        // Measure solid angle of a rectangular pixel neighbourhood.
        const double dx=2.*c[12]*c[13]/cam.W, dy=2.*c[12]/cam.H;
        const double X=(x-.5*cam.W)*dx-a.x*OFF.lens.invFocus;
        const double Y=(y-.5*cam.H)*dy-a.y*OFF.lens.invFocus;
        auto angle=[](double x,double y){return std::atan2(x*y,std::sqrt(x*x+y*y+1));};
        const double k=.05, l=dx*k, m=dy*k;
        const double solid=angle(X+l,Y+m)+angle(X-l,Y-m)-angle(X+l,Y-m)-angle(X-l,Y+m);
        assert(std::abs(cam.pixelPdfW(b.direction)*solid/(4*k*k)-1.)<4e-6);
    }
}

static void weatherPupil(int blades) {
    const Lens l{.35f,.034f,.012f,.815f,blades};
    const int samples=pupil::samples(l);
    double x=0,y=0,xx=0,xy=0,yy=0;
    assert(samples>=64 && samples<80);
    for(int i=0;i<samples;++i) {
        const auto p=pupil::quadrature(l,i);
        const double a=p.x/l.radiusX,b=p.y/l.radiusY;
        assert(a*a+b*b<=1.00001);
        x+=a; y+=b; xx+=a*a; xy+=a*b; yy+=b*b;
    }
    assert(std::abs(x/samples)<1.e-6 && std::abs(y/samples)<1.e-6);
    assert(std::abs((xx-yy)/samples)<1.e-6 && std::abs(xy/samples)<1.e-6);
    const double expected=blades?(2.+std::cos(2.*PI/blades))/6.:.5;
    std::printf("aperture %d count %d moment %.6f expected %.6f\n",blades,samples,(xx+yy)/samples,expected);
    assert(std::abs((xx+yy)/samples-expected)<1.e-6);
}

int main() {
    Stream rng;
    const auto p=samplePupil(rng);
    assert(rng.count==0 && p.x==0.f && p.y==0.f);
    assert(pupil::samples({})==1);
    for(int n=0;n<=16;++n) if(n==0 || n>=3) weatherPupil(n);
    for(int n:{0,3,4,5,6,9,16}) { aperture(n); mapping(n); }
    std::puts("PASS normalized aperture, focus, reciprocal projection and directional density");
}
