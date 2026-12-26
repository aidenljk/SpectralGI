#include "../../native/transport/hero_control.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>

static float magnitude(V v) {
    return std::max({std::fabs(v.x),std::fabs(v.y),std::fabs(v.z)});
}

static void conditional(bool trim) {
    unsigned seed=178569u;
    V cross=gray(0.f),average=gray(0.f);
    double loss=0.,base=0.,worst=0.;
    constexpr int N=32768;
    for(int pass=0;pass<N;++pass) {
        const V a=heroControl::coefficient(cross,float(pass),average);
        const unsigned word=randomWord(seed)&0x3fffffu;
        const unsigned selected=randomWord(seed)>>30;
        V corrected{},observed{},x{},delta{};
        for(unsigned j=0;j<4;++j) {
            Wavelengths w=balancedPacket((word|(j<<22))*(1.f/16777216.f));
            const V signal=heroControl::residual(w);
            terminateSecondary(w);
            const V c=spectrumToRgb(sp(.48f),w);
            const V d=a*signal;
            delta=delta+d;
            if(j==selected) { observed=c; x=signal; corrected=c-d; }
        }
        worst=std::max(worst,.25*double(magnitude(delta)));
        if(pass) cross=heroControl::learn(cross,x,observed,average,trim);
        average=average+(corrected-average)*(1.f/(pass+1));
        const V c=corrected-gray(.48f),r=observed-gray(.48f);
        loss+=dot3(c,c); base+=dot3(r,r);
    }
    std::printf("previous-iteration fit, trim=%d, conditional residual %.8g, relative loss %.6g\n",
                int(trim),worst,loss/base);
    assert(worst<1.e-6 && loss<.06*base);
    assert(magnitude(average-gray(.48f))<.005f);
    const V test=heroControl::coefficient(vec(-1.f,100.f,500.f),1,vec(1.f,.4f,77.f));
    assert(test.x>=0.f && test.y<=.4f && test.z<=1.f);
}

int main() {
    conditional(false);
    conditional(true);
    constexpr int count=65536;
    double sum=0.,base=0.,corrected=0.,wrong=0.;
    float worst=0.f;
    assert(magnitude(heroControl::predict(gray(1.f),0,gray(1.f),2))==0.f);
    unsigned seed=646295u;
    for(int i=0;i<count;++i) {
        const unsigned word=randomWord(seed)&0x3fffffu;
        const V history=vec(29.f,52.f,59.f),sq=vec(37.f,67.f,82.f);
        const int mode=1+(i%4);
        const V predict=heroControl::predict(history,64.f,sq,mode);
        V integral=gray(0.f);
        for(int r=0;r<4;++r) {
            Wavelengths w=balancedPacket((word|(unsigned(r)<<22))*(1.f/16777216.f));
            const V control=heroControl::residual(w)*predict;
            integral=integral+control;
            // A hero-dependent rejection is deliberately correlated
            // with sensor response. The detector correction still
            // belongs to every path, including black ones.
            const float lambda=w.l[0];
            const float response=.65f-.30f*std::tanh((lambda-590.f)/36.f);
            const bool accept=lambda<606.f;
            terminateSecondary(w);
            const V c=spectrumToRgb(sp(accept?response:0.f),w);
            const V a=c-control;
            const V b=accept?a:c;
            const V target=vec(.15f,.82f,.95f);
            base+=dot3(c-target,c-target);
            corrected+=dot3(a-target,a-target);
            sum+=a.x-c.x;
            wrong+=b.x-c.x;
        }
        worst=std::max(worst,magnitude(integral)*.25f);
    }
    std::printf("hero control, rotation residual %.8g, dR %.8g, gated dR %.7g, squared loss ratio %.6g\n",
        worst,sum/(4*count),wrong/(4*count),corrected/base);
    assert(worst<1.5e-6 && std::abs(sum/(4*count))<2.e-7);
    assert(std::abs(wrong/(4*count))>.01);
    assert(corrected<.55*base);
}
