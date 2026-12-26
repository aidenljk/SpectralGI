// Angular factor of finite ice. The proposal remains cosine-weighted.
// Verify the packed representation in the actual BSDF, including rejected
// displacements, chart orientation changes and the two exit populations.
#include "../../native/bsdf.cuh"
#include "../../native/slab.cuh"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <random>

namespace {
void require(bool condition,const char* why) {
    if(!condition) { std::fprintf(stderr,"%s\n",why); std::exit(1); }
}
V ray(int axis,float sign,float z,float angle) {
    const float r=std::sqrt(std::max(0.f,1.f-z*z));
    return diffusion::basis(axis,r*std::cos(angle),r*std::sin(angle),z*sign);
}
float response(int axis,float sign,V u,float a,bool local,V wo,V wi) {
    Bsdf m{};
    m.diffuse=gray(1.f); m.alpha=.4f; m.f0=gray(.04f);
    m.lambertOnly=m.granular=true;
    m.ng=m.ns=diffusion::basis(axis,0.f,0.f,sign);
    m.layer.share=iceDirection::encode(axis,u,a,local);
    require(!m.layer.grain() && !m.layer.frosted() && !m.layer.snow() &&
            !m.layer.transmission() && !m.layer.sheen(),"layer alias");
    auto p=evalBsdfParts(m,wo,wi);
    require(p.pdf>0.f && std::abs(p.pdf*PI-dot3(m.ng,wi))<2.e-6f,"changed density");
    return p.diff/p.pdf;
}
void angular() {
    std::mt19937 gen(81193);
    auto uniform=[&]{return float(gen()>>8)*(1.f/16777216.f);};
    float lo=10.f,hi=0.f,worst=0.f;
    for(int i=0;i<180000;i++) {
        const int axis=i%3;
        const float sign=i&1?1.f:-1.f;
        const V t=ray(axis,sign,0.f,2.f*PI*uniform());
        const V wo=ray(axis,sign,std::max(1.e-5f,uniform()),2.f*PI*uniform());
        const V wi=ray(axis,sign,std::max(1.e-5f,uniform()),2.f*PI*uniform());
        const float a=i%3?.81f:.81f*uniform();
        for(bool local:{true,false}) {
            const float f=response(axis,sign,t,a,local,wo,wi);
            const float r=response(axis,sign,local?t:t*(-1.f),a,local,wi,wo);
            worst=std::max(worst,std::abs(f-r));
            lo=std::min(lo,f);hi=std::max(hi,f);
            require(std::isfinite(f) && f>=0.f,"negative kernel");
        }
    }
    std::printf("direction pairs 360000 range %.8f..%.8f reversal %.3g\n",lo,hi,worst);
    require(lo<.07f && hi>3.f && worst<2.e-6f,"angular reversal");
}
void mass() {
    double err=0,side=0,pred=0;
    for(int i=0;i<=4096;i++) {
        const float t=float(i)/4096.f;
        const float x=iceDirection::partition(t,iceDirection::Broad);
        const float y=iceDirection::partition(t,iceDirection::Forward);
        require(x>=t-1.e-7f && x<=1.f && y>=0.f && y<=t+1.e-7f,"exit population");
        side=std::max(side,std::abs(.25*x+.75*y-t));
    }
    // At fixed zenith angles, integrate all azimuths of the incident
    // tangent and of the outgoing direction. Reject a quadrant locally
    // to exercise the folded event under an asymmetric mask.
    constexpr int n=128;
    for(float row:{1.f,5.f,12.f,14.f,21.f,25.f})
        for(float r:{.009f,.07f,.19f,.82f}) for(float u:{.005f,.3f,.93f}) {
            const V wo=ray(2,1.f,u,.13f);
            for(auto family:{iceDirection::Broad,iceDirection::Forward}) {
                const float a=iceDirection::memory(row,r,family);
                require(a>=0.f && a<=.81f,"direction bound");
                double mean=0,cosine=0;
                for(int j=0;j<n;j++) {
                    const V t=ray(2,1.f,0.f,2*PI*j/n);
                    for(int k=0;k<n;k++) {
                        const float f=response(2,1.f,t,a,j<n/4,wo,ray(2,1.f,.332f,2*PI*k/n));
                        mean+=f;
                        cosine-=dot3(t,wo)*f;
                    }
                }
                err=std::max(err,std::abs(mean/(n*n)-1.));
                pred=std::max(pred,std::abs(cosine/(n*n)-.5*a*(1.-u*u)));
            }
        }
    std::printf("flux %.3g exit fraction %.3g displacement moment %.3g\n",err,side,pred);
    require(err<2.e-6 && side<2.e-7 && pred<.00035,"mass or first moment");
}
}
int main() {
    angular();mass();
    std::puts("PASS ice direction");
}