#pragma once
#include "spectrum.cuh"

// Two separable positive-sign Fourier passes. Each warp group owns one
// line, the shared-memory transform has no inter-block dependencies.
// The spectrum is in amplitudes, so this is an unscaled inverse DFT.
namespace sea {
extern "C" __global__ void seaModes(Transform t) {
    const unsigned index=blockIdx.x*blockDim.x+threadIdx.x;
    const int layer=index/CELLS;
    t.modes[index]=mode(t.wind,layer,index%N,index/N%N);
}
SG void butterfly(float2* a,const float2* twiddle) {
    const int j=threadIdx.x;
    #pragma unroll
    for(int span=1;span<N;span*=2) {
        __syncthreads();
        const int k=j&(span-1),i=2*j-k;
        const auto u=a[i],v=a[i+span],w=twiddle[k*(N/2)/span];
        const float x=v.x*w.x-v.y*w.y,y=v.x*w.y+v.y*w.x;
        a[i]=make_float2(u.x+x,u.y+y);
        a[i+span]=make_float2(u.x-x,u.y-y);
    }
    __syncthreads();
}
SG void roots(float2* table) {
    const unsigned i=threadIdx.x;
    float s,c;
    sincosf((2.f*PI/N)*i,&s,&c);
    table[i]=make_float2(c,s);
}
extern "C" __global__ void seaRows(Transform t) {
    __shared__ float2 a[N],twiddle[N/2];
    roots(twiddle);
    const unsigned start=blockIdx.x*N;
    #pragma unroll
    for(unsigned x=threadIdx.x;x<N;x+=N/2) {
        const auto f=evolve(t.modes[start+x],t.time);
        a[__brev(x)>>(32-LOG)]=make_float2(f.x,f.y);
    }
    butterfly(a,twiddle);
    #pragma unroll
    for(unsigned x=threadIdx.x;x<N;x+=N/2)
        t.rows[start+x]={a[x].x,a[x].y,0.f,0.f};
}

SG void bordered(float* h,int x,int z,float height) {
    const int at=(z+1)*STRIDE+x+1;
    h[at]=height;
    // Duplicate a one-knot left border and a two-knot right border.
    // This makes all 4x4 optical stencils contiguous through the seam.
    const int dx=x<2?N:x==N-1?-N:0,dz=(z<2?N:z==N-1?-N:0)*STRIDE;
    if(dx) h[at+dx]=height;
    if(dz) h[at+dz]=height;
    if(dx && dz) h[at+dx+dz]=height;
}
extern "C" __global__ void seaColumns(Transform t) {
    __shared__ float2 a[N],twiddle[N/2];
    roots(twiddle);
    const unsigned layer=blockIdx.x/N,x=blockIdx.x%N;
    #pragma unroll
    for(unsigned z=threadIdx.x;z<N;z+=N/2) {
        auto f=t.rows[layer*CELLS+z*N+x];
        a[__brev(z)>>(32-LOG)]=make_float2(f.x,f.y);
    }
    butterfly(a,twiddle);
    #pragma unroll
    for(unsigned z=threadIdx.x;z<N;z+=N/2)
        bordered(t.controls+layer*PADDED,x,z,a[z].x);
}

extern "C" __global__ void seaSlopes(Transform t) {
    const unsigned index=blockIdx.x*blockDim.x+threadIdx.x;
    const int band=index/CELLS;
    const auto s=sample<false>(t.controls+band*PADDED,float(index%N),float(index/N%N),float(N)/period(band));
    t.slopes[band*MIPS+index%CELLS]={s.x,s.z,s.x*s.x+s.z*s.z,0.f};
}
extern "C" __global__ void seaReduce(Transform t,int level) {
    const unsigned id=blockIdx.x*blockDim.x+threadIdx.x;
    const int length=N>>level,band=id/(length*length);
    if(band>=BANDS) return;
    const int index=id%(length*length),x=index%length,z=index/length;
    F4* data=t.slopes+band*MIPS;
    const F4* p=data+offset(level-1)+4*z*length+2*x;
    const V sum=color3(p[0])+color3(p[1])+color3(p[2*length])+color3(p[2*length+1]);
    data[offset(level)+index]=four(sum*.25f,0.f);
}

// Downward acceleration of the unconstrained wind sea. A real projection
// of a complex travelling field A has coefficient (A(k)+conj(A(-k)))/2.
// Pack two real fields into each complex transform. Each line produces all
// four times and reuses the scratch allocation of the height transform.
SG void advance(float2& a,float c,float s) {
    a=make_float2(a.x*c-a.y*s,a.x*s+a.y*c);
}
SG float2 twoAges(float2& a,float2& b,float2 forward,float2 reverse) {
    const float x=a.x+b.x,y=a.y-b.y;
    advance(a,forward.x,forward.y);
    advance(b,reverse.x,reverse.y);
    const float2 value=make_float2(x-(a.y-b.y),y+(a.x+b.x));
    advance(a,forward.x,forward.y);
    advance(b,reverse.x,reverse.y);
    return value;
}
SG void acceleration(Transform t,unsigned band,unsigned x,unsigned z,float2& recent,float2& old) {
    const auto* modes=t.modes+band*CELLS;
    const auto a=modes[z*N+x],b=modes[((-z)&(N-1))*N+((-x)&(N-1))];
    const float cycles=fmaxf(a.z,b.z);
    recent=old=make_float2(0.f,0.f);
    if(cycles==0.f) return;
    const int i=int(x)-int(x>=N/2)*N,j=int(z)-int(z>=N/2)*N;
    const float omega=cycles*float(TWO_PI/LOOP);
    // The history is bilinear. Undo half the B-spline compensation.
    const float scale=(.5f/GRAVITY)*omega*omega*rsqrtf(splineGain(i)*splineGain(j));
    const auto q=evolve(a,t.time),r=evolve(b,t.time);
    float2 pos=make_float2(q.x*scale,q.y*scale),neg=make_float2(r.x*scale,r.y*scale);
    const float drift=DRIFT*t.wind.speed*(2.f*PI/period(band))*(i*t.wind.x+j*t.wind.z);
    float2 p,n;
    sincosf((omega-drift)*BREAK_STEP,&p.y,&p.x);
    sincosf((omega+drift)*BREAK_STEP,&n.y,&n.x);
    recent=twoAges(pos,neg,p,n);
    old=twoAges(pos,neg,p,n);
}
extern "C" __global__ void seaBreakRows(Transform t) {
    __shared__ float2 a[N],b[N],twiddle[N/2];
    roots(twiddle);
    const unsigned band=blockIdx.x/N,z=blockIdx.x%N;
    #pragma unroll
    for(unsigned x=threadIdx.x;x<N;x+=N/2) {
        const unsigned i=__brev(x)>>(32-LOG);
        acceleration(t,band,x,z,a[i],b[i]);
    }
    butterfly(a,twiddle);
    butterfly(b,twiddle);
    #pragma unroll
    for(unsigned x=threadIdx.x;x<N;x+=N/2)
        t.rows[blockIdx.x*N+x]={a[x].x,a[x].y,b[x].x,b[x].y};
}
extern "C" __global__ void seaBreakColumns(Transform t) {
    __shared__ float2 a[N],b[N],twiddle[N/2];
    roots(twiddle);
    const unsigned band=blockIdx.x/N,x=blockIdx.x%N;
    #pragma unroll
    for(unsigned z=threadIdx.x;z<N;z+=N/2) {
        const unsigned i=__brev(z)>>(32-LOG);
        const F4 v=t.rows[band*CELLS+z*N+x];
        a[i]=make_float2(v.x,v.y);
        b[i]=make_float2(v.z,v.w);
    }
    butterfly(a,twiddle);
    butterfly(b,twiddle);
    #pragma unroll
    for(unsigned z=threadIdx.x;z<N;z+=N/2)
        t.history[band*CELLS+z*N+x]={a[z].x,a[z].y,b[z].x,b[z].y};
}
} // namespace sea
