#include "../../native/atmosphere/lunar_print.h"
#include <cassert>
#include <cmath>
#include <cstdio>

int main() {
    float c[CAMERA_FLOATS]{};
    c[3]=1; c[8]=1; c[10]=1;
    c[12]=tanf(35*PI/180); c[13]=16.f/9;
    c[C_MOON]=c[C_ROLLOFF]=1;
    constexpr unsigned flags=SKY_MODEL|LUNAR_PROFILE;
    c[C_FEATURES]=float(flags);
    c[C_SUN]=-1; c[C_SUN+1]=-.00001f;
    constexpr int w=1920,h=1080;
    auto plate=[&] { return lunar::frame(c,w,h,0); };
    auto cone=[&](float degrees) { c[C_MOON_OM]=float(2.*std::pow(std::sin(degrees*3.141592653589793/720.),2.)); };
    cone(.52f);
    auto earth=plate();
    assert(lunar::inFrame(earth,960,540));
    assert(earth.target>3.9f);
    // A resolved disc should preserve relief even if reconstruction has
    // limited every sunlit texel to the same maximum. Exposure is chosen
    // by framing; lake highlights retain their separate response.
    cone(3.2f);
    auto resolved=plate();
    assert(resolved.target>.55f && resolved.target<.60f);
    auto ripples=lunar::frame(c,w,h,0,0.f,true);
    const float size=45.f*ripples.radius/(c[12]*ripples.axis.x);
    assert(fabsf(ripples.target-(.60f+3.4f/(1.f+size*size)))<1.e-5f);
    auto test=resolved;
    test.reference=700.f;
    auto sea=lunar::bracket(test,gray(64.f),1,1,7.5f,false);
    auto peak=lunar::bracket(test,gray(64.f),1,1,15.f,false);
    assert(peak.x>1.55f*sea.x && peak.x<1.2f && sea.x>.4f);
    cone(.52f);
    assert(!lunar::inFrame(earth,800,540));
    assert(fabsf(earth.radius*h/c[12]-7.f)<.005f);
    assert(fabsf(2*PI*c[C_MOON_OM]-6.4692e-5f)<1.e-9f);
    const V color=vec(257.f,219.f,176.f), dark=gray(.001f);
    assert(lunar::bracket(earth,dark,100.f,0,1,false).x==dark.x);
    assert(lunar::bracket(earth,dark,2.f,1,1,false).x==dark.x);
    auto mirror = [&] { return lunar::frame(c,w,h,0,0.f,true); };
    auto returnLight = mirror();
    assert(returnLight.reference == earth.reference && returnLight.axis.y == -earth.axis.y);
    assert(lunar::reflection(returnLight,color,1,0,1,false).x==color.x);
    assert(lunar::reflection(returnLight,color,1,1,0,false).x==color.x);
    assert(lunar::reflection(returnLight,dark,1,1,1,false).x==dark.x);
    for(float amount:{.2f,.7f,1.f}) for(float share:{.05f,.25f,.5f,1.f}) {
        float last=0;
        for(int i=-48;i<=80;++i) {
            V v=color*exp2f(i*.25f);
            auto t=lunar::reflection(returnLight,v,5.f,amount,share,false);
            auto g=lunar::reflection(returnLight,v,5.f,amount,share,true);
            assert(t.x>last && t.x<=v.x && t.y>=v.y*(1.f-share));
            assert(t.z<=g.z && g.z<=v.z && fabsf(t.x/v.x-t.z/v.z)<1.e-6f);
            last=t.x;
        }
        assert(last<color.x*exp2f(20.f));
    }
    c[C_SUN+1]=.06f;
    assert(mirror().reference==0);
    c[C_SUN+1]=-.00001f;
    assert(lunar::bracket(earth,color,.0001f,1,1,false).x==color.x);
    const V a=lunar::bracket(earth,color,15,1,1,false);
    const V glow=lunar::bracket(earth,color,15,1,1,true);
    assert(a.x>0.f && a.x<glow.x && glow.x<color.x);
    assert(fabsf(a.x/a.z-color.x/color.z)<1.e-6f);
    // A bright cloud just outside the disc must not acquire a seam
    // at either end of the short exposure's support.
    float previous=1.f;
    for(int step=0;step<=4096;++step) {
        const float t=float(step)/4096;
        const float r=earth.radius+earth.margin+(t*1.2f-.1f)*earth.radius*lunar::halo;
        const V ray=unit(earth.axis+vec(0.f,0.f,r));
        const float mask=lunar::weight(earth,ray);
        assert(mask<=previous && previous-mask<.0007f);
        previous=mask;
        const V out=lunar::bracket(earth,color,15,1,1,false,mask);
        assert(out.x>0.f && out.x<=color.x && fabsf(out.x/out.z-color.x/color.z)<1.e-6f);
    }
    assert(previous==0.f);
    assert(lunar::bracket(earth,color,15,1,1,false,0.f).x==color.x);
    for(auto stage:{graphics::Post,graphics::Key,graphics::Illuminant,graphics::Sensor})
        assert(!lunar::frame(c,w,h,graphics::bit(stage)).x1);
    auto sky=lunar::frame(c,w,h,graphics::bit(graphics::Sky));
    assert(sky.x1 && sky.x1==plate().x1);
    auto blur=lunar::frame(c,w,h,graphics::bit(graphics::Sky),.003f);
    assert(blur.x1>=sky.x1 && blur.x0<=sky.x0 && blur.margin>sky.margin);
    assert(blur.radius==sky.radius && blur.axis.x==sky.axis.x);
    assert(!lunar::frame(c,w,h,0,1.f).x1);
    c[C_ROLLOFF]=0; assert(!plate().x1); c[C_ROLLOFF]=1;
    c[C_FEATURES]=SKY_MODEL; assert(!plate().x1);
    c[C_FEATURES]=float(flags|(4u<<MOON_SHIFT)); assert(!plate().x1);
    c[C_FEATURES]=float(flags); c[C_UNDERWATER]=1; assert(!plate().x1); c[C_UNDERWATER]=0;
    c[C_SUN+1]=1; assert(!plate().x1);
    c[C_SUN+1]=-.2f; c[C_SUN]=1; assert(!plate().x1);
    int hits=0;
    for(float diameter:{.1f,.52f,1.25f,3.2f,4.f,5.72f,6.5f}) for(float fov:{1.f,20.f,70.f,110.f}) {
        c[12]=tanf(.5f*fov*PI/180);
        cone(diameter);
        for(int i=0;i<5;++i) {
            const float x=.025f+.235f*i, y=.5f+.11f*i;
            V axis=rayDirectionSized(c,w*x,h*y+.01f,w,h);
            c[C_SUN]=-axis.x; c[C_SUN+1]=-axis.y; c[C_SUN+2]=-axis.z;
            auto region=plate();
            assert(region.x1 && region.y1);
            for(int height:{270,540,720,1080,1440,2160,4320}) {
                const auto other=lunar::frame(c,height*16/9,height,0);
                assert(other.target==region.target && other.reference==region.reference);
                assert(other.radius==region.radius);
                assert(lunar::bracket(other,color,15,1,1,false).x==lunar::bracket(region,color,15,1,1,false).x);
            }
            for(int u=0;u<w;u+=7) for(int v=0;v<h;v+=7) {
                V ray=rayDirectionSized(c,u+.5f,v+.5f,w,h);
                if(dot3(ray-axis,ray-axis)>2.f*c[C_MOON_OM]) continue;
                ++hits;
                assert(lunar::inFrame(region,u,v) && lunar::visible(region,ray));
            }
        }
    }
    std::printf("PASS lunar print projection, exposure and bypasses, %d rays\n",hits);
}
