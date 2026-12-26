// The paired transmission correction shares angular factors with the
// reflected substrate. Check its budget and an independent RGB integral.
#include "../../native/bsdf.cuh"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>

// Exercise the whole LabPBR byte range. Check both the encoded film and
// the independent closed form for K=0 with a coloured transmitting side.
static void powder() {
    using namespace snowFilm;
    double maxDecode=0,maxFlux=0,maxRgb=0,maxSlope=0;
    for(int code=1;code<=190;code++) {
        const float t=code/380.f;
        for(float mass:{1.e-6f,.001f,.05f,.25f,1.f,8.f}) for(float radius:{40.f,100.f,2000.f}) {
            const float exact=scattering(mass,radius);
            const SurfaceLayer layer=snowLayer(exact,t);
            const float S=layer.snow(),q=layer.transmission();
            assert(layer.frosted() && !layer.grain() && layer.sheen()==0.f);
            assert(fabsf(t-layer.leafShare())<1.e-6f && q>0.f && q<=t+1.e-6f);
            maxDecode=std::max(maxDecode,std::abs(double(S-exact)));
            maxSlope=std::max(maxSlope,std::abs(double(1.f/(1.f+S)-1.f/(1.f+exact))));
            for(float d:{0.f,.05f,.4f,.9f,1.f}) {
                const float y=proxy(d,S,t);
                assert(fabsf(backing(y,S,t)-d)<.0004f);
                const float r=(1.f-t)*d;
                for(int nm=360;nm<=830;nm+=10) {
                    const float u=t*foliage::transmit(d,t,foliage::ratio(1,float(nm)));
                    const double K=absorption(mass,float(nm)),x=sqrt(K*(K+2.*S));
                    const double denom=x*cosh(x)+(K+S)*sinh(x);
                    const double rr=S*sinh(x)/denom,tt=x/denom;
                    const auto z=canopy(r,u,S,float(K));
                    maxFlux=std::max({maxFlux,fabs(z.r-rr-r*tt*tt/(1.-r*rr)),fabs(z.t-u*tt/(1.-r*rr))});
                    assert(z.r>=0.f && z.t>=0.f && z.r+z.t<=1.000002f);
                }
                for(unsigned id=0;id<=foliage::Count;id++) {
                    Bsdf b{};
                    b.diffuse=gray(y);
                    b.leaf=true;
                    b.response=foliage::response(id);
                    b.layer=layer;
                    const V R=foliage::rgb(b,1.f)*(1.f-q),T=foliage::rgb(b,-1.f)*q;
                    const V factor=id?foliage::transmissionRGB[id-1]:gray(1.f);
                    for(int c=0;c<3;c++) {
                        const float u=t*foliage::transmit(d,t,component(factor,c));
                        const auto ref=canopy(r,u,S,0.f);
                        maxRgb=std::max({maxRgb,fabs(double(component(R,c)-ref.r)),fabs(double(component(T,c)-ref.t))});
                        assert(component(R,c)>=-1.e-6f && component(T,c)>=0.f && component(R+T,c)<=1.000002f);
                    }
                }
            }
        }
    }
    printf("powder max S %.7g response %.7g flux %.7g RGB %.7g\n",maxDecode,maxSlope,maxFlux,maxRgb);
    fflush(stdout);
    assert(maxDecode<.0008 && maxSlope<5.e-5 && maxFlux<1.e-6 && maxRgb<4.e-6);
}

int main() {
    powder();
    double peak=0,reciprocity=0,furnace=0;
    const V v=unit(vec(1,0,1));
    for(unsigned n=1;n<=foliage::Count;n++) {
        const unsigned m=0x41000104u|((0xa0u+n)<<16);
        assert(foliage::profile(m)==n && !foliage::profile(m&~4u));
        Bsdf b{};
        b.ns=b.ng=vec(0,0,1);
        b.leaf=true;
        b.alpha=.42f;
        b.f0=gray(.04f);
        b.layer.share=.5f;
        b.diffuse=gray(.9f);
        for(unsigned p=0;p<=31;p++) {
            b.response=foliage::response(n,p);
            assert(foliage::profile(b)==n && pigmentId(b)==p && !metalId(b));
        }
        for(int i=0;i<=1880;i++) {
            const float nm=360.f+.25f*i;
            const float ratio=foliage::ratio(n,nm);
            assert(ratio>=0.f && ratio<1.3f);
            for(float t:{.001f,.2f,.5f}) for(float d:{0.f,.25f,.8f,.969f,1.f}) {
                const float transmit=foliage::transmit(d,t,ratio);
                const float total=(1.f-t)*d+t*transmit;
                peak=std::max(peak,double(total));
                assert(transmit>=0.f && total<=1.000001f);
            }
        }
        for(int coat:{0,97,207,255}) {
            b.coat=coat;
            b.pSpec=specularProbability(b,v.z,v);
            V sum=gray(0.f);
            constexpr int N=128;
            for(int j=-N;j<N;j++) for(int i=0;i<N;i++) {
                const float phi=2.f*PI*(i+.5f)/N,z=(j+.5f)/N,r=sqrtf(1.f-z*z);
                const V l=vec(r*cosf(phi),r*sinf(phi),z);
                Bsdf rev=b;
                if(z<0.f) { rev.ng=-b.ng; rev.ns=-b.ns; }
                rev.pSpec=specularProbability(rev,fabsf(z),l);
                const auto a=evalBsdf(b,v,l),c=evalBsdf(rev,l,v);
                for(int k=0;k<3;k++) {
                    const double x=component(a.value,k)*v.z,y=component(c.value,k)*fabsf(z);
                    reciprocity=std::max(reciprocity,fabs(x-y));
                }
                sum=sum+a.value*(2.f*PI/(N*N));
            }
            furnace=std::max(furnace,double(maximum(sum)));
            printf("leaf %u coat %d furnace %.5f %.5f %.5f\n",n,coat,sum.x,sum.y,sum.z);
        }
    }
    printf("max budget %.8f reciprocity %.8g energy %.6f\n",peak,reciprocity,furnace);
    assert(reciprocity<1.e-5 && peak>=.999 && furnace<1.);
    puts("PASS paired leaf transmission");
}
