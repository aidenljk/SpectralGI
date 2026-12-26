#pragma once
// Importance sampling of a lat-long sky. The table controls the
// proposal only. Shading always evaluates the actual radiance.
namespace dome {
constexpr int cells=ENV_W*ENV_H;
constexpr int tickets=1<<24;      // random01 has exactly 24 random bits
constexpr int reserve=1;
constexpr float step=1.f/tickets;
static_assert(cells*reserve<tickets && ENV_H%2==0 && !(ENV_W&(ENV_W-1)));

// Store 1 - |cos(theta)|, measured from the nearer pole. A polar
// direction can have y rounded to one and still carry a nonzero radius.
SG float height(int row) {
    if(row==ENV_H/2) return 1.f;
    const float s=sinf(row*(PI/(2*ENV_H)));
    return 2.f*s*s;
}
SG F4 cell(int row,float power) {
    const int ring=min(row,ENV_H-1-row);
    const float h=height(ring),span=height(ring+1)-h;
    // Integrate over the cell, in steradians. Retain a tiny floor even
    // for a black bake. Features between quadrature points can be bright.
    return {h,span,0.f,(fminf(fmaxf(power,0.f),1.e29f)+1.e-10f)*span*(2.f*PI/ENV_W)};
}
SG void rowCdf(F4* env,float* cdf,int y) {
    float sum=0.f;
    for(int i=y*ENV_W;i<(y+1)*ENV_W;++i) {
        sum+=env[i].w;
        cdf[i]=sum;
    }
    cdf[cells+y]=sum;
}
SG int endpoint(int count,float mass,float total) {
    return count*reserve+int(clampf(mass/total,0.f,1.f)*(tickets-reserve*cells));
}
// Independent rows read the same sums in the same order. Each global
// CDF interval has a positive integer width. The evaluated PDF uses
// those widths too, even for a sun thousands of times brighter than sky.
SG void finishRow(F4* env,float* cdf,int y) {
    float start=0.f,total=0.f;
    #pragma unroll 1
    for(int i=0;i<ENV_H;++i) {
        if(i==y) start=total;
        total+=cdf[cells+i];
    }
    if(!y) cdf[ENV_CDF-1]=total;
    int prior=endpoint(y*ENV_W,start,total);
    for(int i=y*ENV_W;i<(y+1)*ENV_W;++i) {
        const int end=i+1==cells?tickets:endpoint(i+1,start+cdf[i],total);
        cdf[i]=end*step;
        env[i].w=((end-prior)*step)*(ENV_W/(2.f*PI))/env[i].y;
        prior=end;
    }
    cdf[cells+ENV_H+y]=prior*step;
}
SG int index(V d) {
    const float u=atan2f(d.z,d.x)*(ENV_W/(2.f*PI));
    const int x=__float2int_rd(u)&(ENV_W-1);
    const float r=sqrtf(d.x*d.x+d.z*d.z);
    const int i=min(ENV_H/2-1,int(atan2f(r,fabsf(d.y))*(ENV_H/PI)));
    const int y=d.y<0.f?ENV_H-1-i:i;
    return y*ENV_W+x;
}
// Keep rounding of azimuth and inclination on the selected side of a
// texel boundary. The guard is less than one microradian in azimuth.
SG float interior(float u) { return clampf(u,1.f/65536,1.f-1.f/65536); }
SG V direction(int x,int y,F4 e,float u,float v) {
    // No lower neighbour at the pole. Here the angular radius grows
    // with sqrt(v). Preserve every positive jitter and nudge only zero
    // so the azimuth still survives a reverse lookup.
    const float t=e.x==0.f?clampf(v,0x1p-34f,1.f-1.f/65536):interior(v);
    const float h=e.x+t*e.y;
    const float r=sqrtf(h*(2.f-h));
    const float a=((x>=ENV_W/2?x-ENV_W:x)+interior(u))*(2.f*PI/ENV_W);
    float s,c;
    sincosf(a,&s,&c);
    return vec(r*c,y<ENV_H/2?1.f-h:h-1.f,r*s);
}
} // namespace dome

SG float envTotal() { return params.envCdf?params.envCdf[ENV_CDF-1]:0.f; }
SG V envRadiance(V d) { return skyRadiance(d); }
SG float envPdf(V d) {
    // Azimuth is undefined on the exact axis, a set of measure zero.
    if(!params.envCdf || !(d.x*d.x+d.z*d.z>0.f)) return 0.f;
    return params.env[dome::index(d)].w;
}
SG int upperBound(const float* cdf,int n,float target) {
    int lo=0,hi=n-1;
    while(lo<hi) { int mid=(lo+hi)>>1; if(cdf[mid]>target) hi=mid; else lo=mid+1; }
    return lo;
}
SG V envSampleDirection(float xi,float u,float v,float& pdf) {
    const float* cdf=params.envCdf;
    const int y=upperBound(cdf+dome::cells+ENV_H,ENV_H,xi);
    const int x=upperBound(cdf+y*ENV_W,ENV_W,xi);
    const F4 e=params.env[y*ENV_W+x];
    pdf=e.w;
    return dome::direction(x,y,e,u,v);
}
SG bool sampleEnv(unsigned& seed,V& dir,V& radiance,float& pdf) {
    if(!(envTotal()>0.f)) return false;
    const float xi=random01(seed),u=random01(seed),v=random01(seed);
    dir=envSampleDirection(xi,u,v,pdf);
    radiance=skyRadiance(dir);
    return pdf>0.f;
}
#ifdef SPECTRALGI_REALTIME
extern "C" __global__ void __raygen__envBake() {
    const uint3 id=optixGetLaunchIndex();
    F4 e=dome::cell(id.y,0.f);
    V sum=gray(0.f);
    for(int j=0;j<2;++j) for(int i=0;i<2;++i)
        sum=sum+skyRadiance(dome::direction(id.x,id.y,e,.25f+.5f*i,.25f+.5f*j));
    params.env[id.y*ENV_W+id.x]=dome::cell(id.y,luminance(sum)*.25f);
}
extern "C" __global__ void __raygen__envRows() {
    dome::rowCdf(params.env,params.envCdf,int(optixGetLaunchIndex().x));
}
extern "C" __global__ void __raygen__envMarginal() {
    dome::finishRow(params.env,params.envCdf,int(optixGetLaunchIndex().x));
}
#endif
