#pragma once
#include <cuda_runtime.h>
#include "shared.h"

#define SG static __forceinline__ __device__
constexpr float PI = 3.14159265358979323846f;
using V = float3;
SG V vec(float x,float y,float z) { return make_float3(x,y,z); }
SG V gray(float a) { return vec(a,a,a); }
SG V operator+(V a,V b) { return vec(a.x+b.x,a.y+b.y,a.z+b.z); }
SG V operator-(V a,V b) { return vec(a.x-b.x,a.y-b.y,a.z-b.z); }
SG V operator-(V a) { return vec(-a.x,-a.y,-a.z); }
SG V operator*(V a,V b) { return vec(a.x*b.x,a.y*b.y,a.z*b.z); }
SG V operator*(V a,float b) { return vec(a.x*b,a.y*b,a.z*b); }
SG V operator/(V a,float b) { return a*(1.0f/b); }
SG float dot3(V a,V b) { return a.x*b.x+a.y*b.y+a.z*b.z; }
SG V cross3(V a,V b) { return vec(a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x); }
SG V unit(V a) { return a*rsqrtf(fmaxf(dot3(a,a),1.0e-22f)); }
SG float clampf(float x,float lo,float hi) { return fminf(hi,fmaxf(lo,x)); }
SG float sat(float x) { return clampf(x,0.f,1.f); }
SG V mix3(V a,V b,float t) { return a*(1.f-t)+b*t; }
SG float maximum(V a) { return fmaxf(a.x,fmaxf(a.y,a.z)); }
SG float component(V a,int c) { return c==0?a.x:(c==1?a.y:a.z); }
SG V color3(F4 a) { return vec(a.x,a.y,a.z); }
SG F4 four(V a,float w) { return {a.x,a.y,a.z,w}; }
SG V read3(const float* f) { return vec(f[0],f[1],f[2]); }
SG V position(Vertex a) { return vec(a.x,a.y,a.z); }
SG float luminance(V a) { return dot3(a,vec(.2126f,.7152f,.0722f)); }
SG float srgbToLinear(float x) { return x*(x*(x*.305306f+.682171f)+.0125229f); }
SG V linear(V c) { return vec(srgbToLinear(c.x),srgbToLinear(c.y),srgbToLinear(c.z)); }
SG V rgb24(unsigned c) { return vec((c>>16)&255,(c>>8)&255,c&255)*(1.f/255.f); }
SG V rgbaVertex(unsigned c) { return vec(c&255,(c>>8)&255,(c>>16)&255)*(1.f/255.f); }
SG unsigned hash32(unsigned x) {
    x^=x>>16; x*=0x7feb352dU; x^=x>>15; x*=0x846ca68bU; return x^(x>>16);
}
SG float random01(unsigned& state) {
    state=state*747796405u+2891336453u;
    unsigned x=((state>>((state>>28)+4))^state)*277803737u;
    return ((x^(x>>22))>>8)*(1.f/16777216.f);
}
SG V cosineDirection(V n,unsigned& seed) {
    float r=sqrtf(random01(seed)),a=2.f*PI*random01(seed),s,c;
    sincosf(a,&s,&c);
    V t=unit(cross3(fabsf(n.y)<.9f?vec(0,1,0):vec(1,0,0),n));
    return t*(r*c)+cross3(n,t)*(r*s)+n*sqrtf(fmaxf(0.f,1.f-r*r));
}
SG V offsetPoint(V p,V ng,V out) {
    // The sign always follows the outgoing geometric hemisphere, including TIR.
    float e=fmaxf(.00045f,1.8e-7f*fmaxf(fabsf(p.x),fmaxf(fabsf(p.y),fabsf(p.z))));
    return p+ng*(dot3(out,ng)>=0.f?e:-e);
}
SG unsigned kind(unsigned material) { return material&255u; }
SG bool dielectric(unsigned m) { unsigned k=kind(m); return k>=1 && k<=3; }

// Three representative wavelengths (red, green, blue). The water and crown-glass
// indices are close together deliberately: a parallel slab exits parallel.
SG float indexOf(unsigned m,int band) {
    if(kind(m)==3) return band==0?1.3311f:band==2?1.3371f:1.3335f;
    if(kind(m)==1 || kind(m)==2) return band==0?1.51432f:band==2?1.52238f:1.51852f;
    return 1.f;
}
SG V extinction(unsigned m) {
    if(kind(m)==3) return vec(.155f,.040f,.021f);  // absorption per Minecraft block
    if(kind(m)==1) return vec(.008f,.003f,.005f);
    if(kind(m)==2) {
        V c=rgb24(m>>8);
        return vec(-logf(.15f+.845f*c.x),-logf(.15f+.845f*c.y),-logf(.15f+.845f*c.z));
    }
    return gray(0.f);
}
SG V beer(unsigned medium,float distance) {
    if(!dielectric(medium)) return gray(1.f);
    V a=extinction(medium)*(-distance);
    return vec(expf(a.x),expf(a.y),expf(a.z));
}
struct Media { unsigned current, outer; };
struct Boundary { unsigned from,to; Media next; };
SG Boundary boundary(Media m,unsigned material,bool geometricFront) {
    // Do not pop for a reflection. Recover an unmatched back face on camera rays
    // born inside a volume; an opaque attachment simply terminates the segment.
    if(kind(material)==3 || kind(material)==1) material=kind(material);
    if(m.current==material)
        return {m.current,m.outer,{m.outer,0}};
    if(!geometricFront && !m.current && kind(material)!=3)
        return {material,0,{0,0}};
    return {m.current,material,{material,m.current}};
}
SG V waterNormal(V n,V p,float time) {
    if(fabsf(n.y)<.92f || time<0.f) return n;
    float x=p.x,z=p.z;
    float a=cosf(1.63f*x+.68f*z+1.26f*time);
    float b=cosf(-1.28f*x+2.34f*z-1.51f*time+.76f*sinf(.52f*x+.37f*z));
    float c=cosf(3.67f*x+2.04f*z+1.78f*time);
    float k=.76f*cosf(.52f*x+.37f*z);
    float dx=.048f*1.63f*a+.043f*(-1.28f+.52f*k)*b+.015f*3.67f*c;
    float dz=.048f*.68f*a+.043f*(2.34f+.37f*k)*b+.015f*2.04f*c;
    V out=unit(vec(-dx,1.f,-dz));
    return n.y>0?out:-out;
}
struct Interface { V reflected,refracted; float fresnel,eta; };
SG Interface solveInterface(V in,V normal,float ni,float nt) {
    float cosI=clampf(-dot3(in,normal),0.f,1.f),eta=ni/nt;
    V reflected=in+normal*(2.f*cosI);
    float sinT2=eta*eta*fmaxf(0.f,1.f-cosI*cosI);
    if(sinT2>=1.f) return {reflected,gray(0.f),1.f,eta};
    float cosT=sqrtf(1.f-sinT2);
    float rs=(ni*cosI-nt*cosT)/fmaxf(1.e-8f,ni*cosI+nt*cosT);
    float rp=(nt*cosI-ni*cosT)/fmaxf(1.e-8f,nt*cosI+ni*cosT);
    return {reflected,in*eta+normal*(eta*cosI-cosT),.5f*(rs*rs+rp*rp),eta};
}
SG Interface interfaceAt(V dir,V ng,V point,unsigned material,Boundary b,int band,float time) {
    V face=dot3(dir,ng)<0.f?ng:-ng;
    V optical=kind(material)==3?waterNormal(face,point,time):face;
    float ni=indexOf(b.from,band),nt=indexOf(b.to,band);
    Interface f=solveInterface(dir,optical,ni,nt);
    // Bump mapping cannot move a ray across the opposite geometric hemisphere.
    if(dot3(dir,optical)>-.001f || dot3(f.reflected,face)<=0.f ||
       (f.fresnel<1.f && dot3(f.refracted,face)>=0.f))
        f=solveInterface(dir,face,ni,nt);
    return f;
}
