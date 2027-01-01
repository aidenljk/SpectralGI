// Independent optical depth for a periodically repeated bilinear
// footprint, plus exact quadrature inside an affine extinction field.
#include "../../native/optics.cuh"
#include "../../native/cloud_shadow.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>

static void coordinates() {
    constexpr int width=16,layers=12;
    float tile[layers][width][width]{};
    CloudShadow s{&tile[0][0][0],width,layers,120,1.f/64.f,.471f,-.245f,.002f};
    for(int l=0;l<layers;l++) for(int j=0;j<width;j++) for(int i=0;i<width;i++)
        tile[l][j][i]=std::exp(-(layers-l)*(.04f+.006f*i+.009f*j));
    const V camera=vec(-203,171,63),p=vec(11,103,-5);
    for(int k=1;k<50;k++) {
        const V d=unit(vec(.4f,.02f*k,-.7f));
        const auto begin=cloud::project(s,p,d,s.base,s.offsetX,s.offsetZ);
        const float below=cloud::transmission(s,p,d);
        assert(below>0.f && below<1.f);
        for(int j=-12;j<=layers*32;j++) {
            const float a=float(j)/(layers*32);
            const V x=p+d*((s.base-p.y+a/s.invHeight)/d.y);
            const auto world=cloud::project(s,x,d,s.base,s.offsetX,s.offsetZ);
            const auto local=cloud::project(s,x-camera,d,s.base-camera.y,
                    s.offsetX+camera.x*s.scale+2,s.offsetZ+camera.z*s.scale-1);
            auto value=[&](cloud::Column c) { return cloud::value(s,c,0); };
            assert(std::abs(value(world)-value(local))<1.e-5f);
            assert(world.lo>=0 && world.lo<layers && world.height>=0.f && world.height<=1.f);
            auto projected=begin;
            projected.lo=world.lo;
            assert(std::abs(value(world)-value(projected))<1.e-5f);
            const float tr=cloud::transmission(s,x,d);
            if(a<=0.f) assert(std::abs(tr-below)<1.e-5f);
            else {
                double u=value(projected),v=cloud::value(s,projected,1);
                double expected=std::pow(u,1.-world.height)*std::pow(v,world.height);
                assert(std::abs(tr-expected)<2.e-5);
            }
        }
    }
    assert(cloud::transmission(s,p,vec(0,-1,0))==1.f);
    assert(cloud::transmission(s,vec(0,200,0),vec(0,1,0))==1.f);
}
static void interpolation() {
    for(int i=0;i<=128;i++) for(int j=0;j<=128;j++) {
        const float h=float(i)/128, base=float(j)/16, top=.428f;
        for(float m : {-base,0.f,.3f*base,base,12.f}) {
            float bottom=top+base+.5f*m;
            float upper=base+.5f*(1.f+h)*m,lower=base+.5f*h*m;
            float v=cloud::remaining(top,bottom,h,upper-lower);
            double integral=top+(1.-h)*(base+.5*(1.+h)*m);
            assert(std::abs(v-integral)<3.e-6);
            for(float q : {-1.e6f,1.e6f,0.f,m}) {
                auto v=cloud::remaining(top,bottom,h,q);
                assert(v>=top && v<=bottom+1.e-6f);
                if(h==0.f) assert(std::abs(v-bottom)<1.e-6f);
                if(h==1.f) assert(v==top);
            }
        }
    }
    assert(std::isfinite(cloud::opticalDepth(0)));
}
int main() {
    LunarDisc m{};
    float marker=1.f;
    m.values=&marker;
    m.axis.w=.00039f;
    const auto low=cloud::budget(false,m,-.1f);
    const auto high=cloud::budget(false,m,-.3f);
    assert(low.side*low.side*low.steps==high.side*high.side*high.steps);
    assert(low.steps>=4*high.steps && high.side==512);
    assert(cloud::budget(false,m,.1f).side==512);
    assert(cloud::budget(true,m,-.1f).side==1024);
    assert(cloud::budget(true,m,-.1f).steps>=2*low.steps);
    m.phase=4;
    assert(cloud::budget(false,m,-.1f).side==512);
    m.phase=0;
    m.axis.w=0.f;
    assert(cloud::budget(false,m,-.1f).side==512);
    coordinates();
    interpolation();
    std::puts("PASS cloud projection, periodic shifts, slice endpoints and affine extinction");
}
