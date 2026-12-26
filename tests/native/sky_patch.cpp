// Addressing of the perspective refinement, including rebasing tails
// for fields that only occupy one hemisphere of the ordinary dome.
#include "../../native/atmosphere/focus.h"
#include "../../native/dome.cuh"
#include "../../native/atmosphere/glow.cuh"
#include "../../native/atmosphere/stars.cuh"
#include <cassert>
#include <cstdio>
#include <vector>

namespace {
void drift() {
    SkyDome sky{};
    sky.width=1536; sky.height=768;
    sky.scale=1.f/1024;
    sky.shadow.base=192;
    sky.shadow.invHeight=1.f/80;
    for(float y:{75.f,316.f}) {
        // Points in the reference plane must be at the same world
        // position under horizontal advection and a vertical movement.
        float origin[]={0,y-.125f,0};
        sky.u=.25f*sky.scale; sky.v=-.14f*sky.scale;
        const float sign=y<192.f?1.f:-1.f;
        const float h=(sign>0.f?192.f+.22f*80:192.f+.66f*80)-y;
        const V d=unit(vec(.33f,sign*.48f,.72f));
        const V anchor=unit(d*(h/d.y)+vec(.25f,.125f,-.14f));
        const auto target=latLongUV(anchor,sky.width,sky.height,0);
        const auto clear=latLongUV(-d,sky.width,sky.height,0);
        sky.cloudMotion=atmosphere::cloudMotion(sky,y,origin);
        const auto actual=skyUV(sky,d);
        assert(actual.a==target.a && fabsf(actual.x-target.x)<.0002f && fabsf(actual.y-target.y)<.0002f);
        const auto opposite=skyUV(sky,-d);
        assert(clear.a==opposite.a && clear.x==opposite.x && clear.y==opposite.y);
        sky.u=sky.v=0;
        assert(atmosphere::cloudMotion(sky,origin[1],origin).w==0);
    }
    float origin[]={0,207.f,0};
    sky.u=.17f*sky.scale;
    sky.width=16; sky.height=8;
    std::vector<float> depth(sky.width*sky.height);
    sky.cloudParallax=depth.data();
    sky.cloudMotion=atmosphere::cloudMotion(sky,207.f,origin);
    assert(sky.cloudMotion.w==3.f);
    for(float y:{-.91f,0.f,.38f}) {
        const V d=unit(vec(.33f,y,.8f));
        const auto fixed=cloudDirection(sky,d);
        assert(fixed.x==d.x && fixed.y==d.y && fixed.z==d.z);
        std::fill(depth.begin(),depth.end(),.025f);
        const auto actual=cloudDirection(sky,d);
        const auto expected=unit(d*40.f+vec(.17f,0,0));
        assert(dot3(actual-expected,actual-expected)<1.e-12f);
        std::fill(depth.begin(),depth.end(),0.f);
    }
    sky.v=-.11f*sky.scale;
    sky.cloudMotion=atmosphere::cloudMotion(sky,207.09f,origin);
    const V step=color3(sky.cloudMotion);
    // Interpolate inverse distance across empty, thin and dense samples.
    // Include the longitude seam and the clamped rows at the poles.
    const float inverse[]={0.f,.00001f,.025f,.1f};
    for(int i=0;i<sky.width*sky.height;i++) depth[i]=inverse[(i+i/sky.width)%4];
    for(float y:{-1.f,-.21f,0.f,.55f,1.f}) for(float z:{-.8f,-.001f,.001f,.8f}) {
        const V d=unit(vec(1.f-std::abs(y),y,z));
        const auto uv=latLongUV(d,sky.width,sky.height,0.f);
        const float row0=(1.f-uv.x)*depth[uv.a]+uv.x*depth[uv.b];
        const float row1=(1.f-uv.x)*depth[uv.c]+uv.x*depth[uv.d];
        const float inv=(1.f-uv.y)*row0+uv.y*row1;
        const V delta=cloudDirection(sky,d)-unit(d+step*inv);
        assert(dot3(delta,delta)<1.e-12f);
    }
}

void check(int w,int h,float elevation,bool film) {
    const float s=std::sin(elevation),c=std::cos(elevation);
    float cam[14]={0,0,0,c,s,0, 0,0,1, -s,c,0,.086f,float(w)/h};
    SkyDome sky{};
    sky.width=32;
    sky.height=16;
    const int rows=film?2048:768;
    auto& p=sky.patch;
    p=atmosphere::focus(cam,w,h,rows,film);
    assert(p.width>=32 && p.width<=(film?2304:896));
    assert(p.height>=32 && p.height<=(film?2304:896));
    const int base=patchStart(sky),n=p.width*p.height,half=sky.width*sky.height/2;
    assert(base==2*half+1+STROKE_SAMPLES);
    // Exercise seam, pole, front, back and both edges independent of
    // resolution. The entire visible image must be in the unblended area.
    for(int y=0;y<=32;y++) for(int x=0;x<=32;x++) {
        const auto d=rayDirectionSized(cam,w*(x/32.f),h*(y/32.f),w,h);
        const auto a=skyUV(sky,d),b=skyUV(sky,-d);
        assert(a.patch==base && a.a>=base && a.d<base+n);
        assert(!b.patch && b.a>=0 && b.d<2*half);
        const float u=(float((a.a-base)%p.width)+a.x+.5f)/p.width;
        const float v=(float((a.a-base)/p.width)+a.y+.5f)/p.height;
        assert(fabsf(u-(.1f+.8f*x/32.f))<1.e-5f && fabsf(v-(.1f+.8f*y/32.f))<1.e-5f);
        assert(patchBorder(p,2*u-1,2*v-1)==0.f);
        assert(dot3(d,patchRay(p,2*u-1,2*v-1))>.999999f);
    }
    for(float sign:{-1.f,1.f}) {
        assert(patchBorder(p,sign*(1.f-1.f/p.width),0.f)>.99999f);
        assert(!skyUV(sky,patchRay(p,sign*1.001f,0.f)).patch);
        assert(!skyUV(sky,patchRay(p,0.f,sign*1.001f)).patch);
        const auto a=skyUV(sky,patchRay(p,.9999f*sign,.9999f*sign));
        assert(a.patch==base && a.d<base+n);
        const auto r=rebase(a,half);
        assert(r.a>=half && r.d<half+n);
    }
    if(w>1000) return;
    std::vector<float> amplitude(half+n),transmission(base+n);
    std::vector<CloudLight> daylight(half+n);
    std::vector<GlowWeights> glow(GLOW_HEADER+half+n);
    sky.glow=glow.data();
    sky.airTransmission=transmission.data();
    sky.drops.amplitude=amplitude.data();
    sky.drops.first=half;
    sky.drops.end=2*half;
    sky.daylight={daylight.data(),0,half};
    for(int i=0;i<n;i++) {
        const float a=float(i)/n;
        amplitude[half+i]=a;
        transmission[base+i]=a;
        daylight[half+i]={2.f*a,a};
        glow[GLOW_HEADER+half+i]={3.f*a,4.f*a,5.f*a};
    }
    const auto d=patchRay(p,-.8f,.4f);
    const auto uv=skyUV(sky,d);
    const float expected=(.1f*p.width-.5f+(.7f*p.height-.5f)*p.width)/n;
    assert(fabsf(cloudDrops::strength(sky.drops,uv)-expected)<1.e-5f);
    assert(fabsf(stellar::through(sky,d)-expected)<1.e-5f);
    const auto a=atmosphere::cloudLookup(sky.daylight,uv);
    assert(fabsf(a.beam-2.f*expected)<1.e-5f && fabsf(a.sky-expected)<1.e-5f);
    assert(fabsf(airglow::weights(sky,uv).z-5.f*expected)<1.e-5f);
    assert(stellar::through(sky,-d)==0.f);
    cam[4]=2.f;
    assert(!atmosphere::focus(cam,w,h,rows,film).width);
}
}
int main() {
    drift();
    for(bool film:{false,true}) for(float a:{0.f,PI*.5f,-1.4f}) {
        check(992,558,a,film);
        check(3840,2160,a,film);
    }
    float cam[14]={0,0,0,0,0,-1, 1,0,0, 0,1,0,.70f,1.7777778f};
    assert(!atmosphere::focus(cam,1920,1080,768,false).width);
    assert(!atmosphere::focus(cam,1920,1080,2048,true).width);
    cam[12]=.035f;
    assert(!atmosphere::focus(cam,100,50,768,false).width);
    puts("Sky patch projection, borders and compact fields OK");
}
