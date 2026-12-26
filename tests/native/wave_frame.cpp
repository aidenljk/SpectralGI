// Reciprocity, directional support and absolute light-adjoint checks
// independent of tracing, reconstruction and environment sampling.
#include "../../native/optics.cuh"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>

static float length3(V w) { return sqrtf(dot3(w,w)); }
static V tangent(V n) { return unit(cross3(n,fabsf(n.y)<.8f?vec(0,1,0):vec(1,0,0))); }

int main() {
    setvbuf(stdout,nullptr,_IONBF,0);
    const V up=vec(0,1,0);
    std::mt19937 rnd(447);
    std::uniform_real_distribution<float> uniform(0.f,1.f);
    auto r=[&](){return uniform(rnd);};
    auto polar=[](V g,V t,float u,float a) {
        return (t*cosf(a)+cross3(g,t)*sinf(a))*sqrtf(1.f-u*u)+g*u;
    };
    int nr=0,nt=0,tir=0,bad=0,regular=0;
    float errR=0.f,errT=0.f,errF=0.f,errMap=0.f,errLen=0.f,errJac=0.f;
    for(int i=0;i<500000;++i) {
        const V g=i%3?polar(up,vec(1,0,0),2.f*r()-1.f,2.f*PI*r()):up;
        const float angle=i%10==0?0.f:i%2?1.8f*r():.13f*r();
        const V n=waveFrame::normal(g,polar(g,tangent(g),cosf(angle),2.f*PI*r()));
        const V w=polar(g,tangent(g),i%7?.0001f+.9999f*r():.0001f+.003f*r(),2.f*PI*r());
        const float a=i%4<2?1.f:1.32f+.05f*r(),b=a==1.f?1.32f+.05f*r():1.f;
        const V mapped=waveFrame::toFacet(w,g,n);
        const float H=waveFrame::projected(w,g,n);
        assert(dot3(mapped,n)>0.f && H>.01f && H<30.f);
        errMap=std::max(errMap,length3(waveFrame::toFace(mapped,g,n)-w));
        const Interface f=waveFrame::solve(-w,g,n,a,b);
        if(waveFrame::ordinary(w,g,n) && waveFrame::ordinary(f.reflected,g,n) &&
           (f.fresnel==1.f || waveFrame::ordinary(-f.refracted,g,n))) {
            const Interface plain=solveInterface(-w,n,a,b);
            assert(length3(plain.reflected-f.reflected)==0.f && length3(plain.refracted-f.refracted)==0.f);
            assert(plain.fresnel==f.fresnel);
            regular++;
        }
        assert(f.fresnel>=0.f && f.fresnel<=1.f);
        assert(dot3(g,f.reflected)>0.f);
        auto reciprocal=[&](V out,V face,V normal) {
            const float j=waveFrame::adjoint(-w,out,g,n);
            const float reverse=waveFrame::adjoint(-out,w,face,normal);
            assert(j>0.f && fabsf(j*reverse-1.f)<2.e-6f);
        };
        reciprocal(f.reflected,g,n);
        const Interface refl=waveFrame::solve(-f.reflected,g,n,a,b);
        errR=std::max(errR,length3(refl.reflected-w));
        errLen=std::max(errLen,fabsf(length3(f.reflected)-1.f));
        nr++;
        if(f.fresnel<1.f) {
            assert(dot3(g,f.refracted)<0.f);
            reciprocal(f.refracted,-g,-n);
            const Interface refr=waveFrame::solve(-f.refracted,-g,-n,b,a);
            // Near critical refraction d cos(t)/d cos(i) diverges. Check
            // the transmitted flux as well as unweighted angles outside
            // the float resolution limit.
            const float cosI=dot3(n,mapped);
            if(cosI>.003f) {
                if(refr.fresnel>=1.f) ++bad;
                errT=std::max(errT,length3(refr.refracted-w));
                errF=std::max(errF,fabsf(refr.fresnel-f.fresnel));
            }
            errLen=std::max(errLen,fabsf(length3(f.refracted)-1.f));
            ++nt;
        } else ++tir;
    }
    std::printf("regular %d R %d T %d TIR %d bad %d, errors map %.6g R %.6g T %.6g F %.6g norm %.6g\n",
                regular,nr,nt,tir,bad,errMap,errR,errT,errF,errLen);
    assert(regular>140000 && nt>250000 && tir>50000 && !bad);
    assert(errMap<3.e-6f && errR<5.e-6f && errT<.0006f && errF<.003f && errLen<2.e-6f);
    // Numerically differentiate x' along chords at fixed out-of-plane y.
    // The adjoint uses projected area, not unprojected solid angle.
    for(float angle:{.04f,.12f,.32f,.65f,1.f}) {
        const V normal=vec(sinf(angle),cosf(angle),0.f),t=vec(cosf(angle),-sinf(angle),0.f);
        for(float y:{0.f,.3f,.7f}) for(int i=-995;i<=995;i++) {
            const float radius=sqrtf(1.f-y*y),x=i*.001f*radius,e=.00025f*radius;
            auto dir=[&](float xx){return vec(xx,sqrtf(radius*radius-xx*xx),y);};
            const V a=waveFrame::toFacet(dir(x+e),up,normal);
            const V b=waveFrame::toFacet(dir(x-e),up,normal);
            const float numerical=dot3(a-b,t)/(.5e-3f*radius);
            const float H=waveFrame::projected(dir(x),up,normal);
            errJac=std::max(errJac,fabsf(numerical-H)/(1.f+H));
        }
    }
    printf("max projected derivative scaled error %.6g\n",errJac);
    assert(errJac<.0015f);

    // RGB photons must use the very same bounded normal as the solve.
    // Check back faces and both analytic and displaced base normals.
    WaveField waves{};
    waves.count=1;
    waves.train[0]={2.7f,1.1f,.35f,.23f};
    const V tilted=unit(vec(.18f,1.f,-.11f));
    for(int i=0;i<32768;++i) {
        const bool back=i&1, displaced=i&2;
        const V g=back?-tilted:tilted;
        const V p=vec(5.f*r(),0.f,5.f*r());
        const V in=-polar(g,tangent(g),.001f+r()*.999f,2.f*PI*r());
        const Boundary b=back?Boundary{3,0,{}}:Boundary{0,3,{}};
        V solved;
        const auto f=interfaceAt(in,tilted,p,3,b,i%3,0,waves,displaced,&solved);
        const V n=waveFrame::normal(g,waterNormal(slopeBase(g,displaced),p,0,waves));
        assert(length3(solved-n)==0.f);
        const auto ref=waveFrame::solve(in,g,n,indexOf(b.from,i%3),indexOf(b.to,i%3));
        assert(f.fresnel==ref.fresnel && length3(f.reflected-ref.reflected)==0.f);
        assert(length3(f.refracted-ref.refracted)==0.f);
        assert(waveFrame::adjoint(in,f.reflected,g,n)>0.f);
    }

    // Radiance proportional to the squared index must be stationary as
    // light is transported in BOTH directions. Tilted, flat and steep
    // facets, with the transmitted projected disk clipped by TIR.
    constexpr int N=1<<19;
    for(float angle:{0.f,.12f,.51f,1.f}) {
        const V n=vec(sinf(angle),cosf(angle),0.f);
        double air=0.,water=0.,jac=0.;
        for(unsigned i=0;i<N;++i) {
            const float u=sqrtf((i+.5f)/N);
            const float phi=float((i*2654435769u)>>8)*(2.f*PI/16777216.f);
            const V w=polar(up,vec(1,0,0),u,phi);
            const float J=waveFrame::projected(w,up,n);
            jac+=J;
            for(int side=0;side<2;side++) {
                const float a=side?1.333f:1.f,b=side?1.f:1.333f;
                const Interface f=waveFrame::solve(-w,up,n,a,b);
                (side?water:air)+=f.fresnel*waveFrame::adjoint(-w,f.reflected,up,n);
                if(f.fresnel<1.f) (side?air:water)+=(1.f-f.fresnel)*f.eta*f.eta*
                    waveFrame::adjoint(-w,f.refracted,up,n);
            }
        }
        std::printf("tilt %.3f projected %.7f flux air %.7f water %.7f\n",angle,jac/N,air/N,water/N);
        assert(fabs(jac/N-1.)<.0001 && fabs(air/N-1.)<.001 && fabs(water/N-1.)<.001);
    }
    std::puts("PASS reciprocal water frame");
}
