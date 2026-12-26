// Independent continuous intersections verify the inverse previous-frame
// lookup for reflected, transmitted and infinite targets. No GPU required.
#include "../../native/live/water_motion.cuh"
#include <cstdio>
#include <cstdlib>
#include <vector>

using namespace waterMotion;
constexpr int W=640,H=384;
static void require(bool ok,const char* why) {
    if(!ok) {std::fprintf(stderr,"FAIL %s\n",why);std::exit(2);}
}
static Film film(float ox,float jx,float jy) {
    return {{ox,2,0, 0,-.8f,-.6f, 1,0,0, 0,.6f,-.8f,.46f,float(W)/H},jx,jy};
}
static F4 lake(const Film& f,float x,float y,float time,bool mirror,float scale) {
    V d=incident(f,x,y,W,H),o=read3(f.c);
    double t=-o.y/d.y,nx=0,nz=0;
    for(int k=0;k<7;++k) {
        const double a=(o.x+t*d.x)*2.1+time*2.7,b=(o.z+t*d.z)*1.6-time*1.9;
        const double h=scale*(.022*sin(a)+.016*cos(b));
        nx=-.022*2.1*scale*cos(a);
        nz= .016*1.6*scale*sin(b);
        t-=(o.y+t*d.y-h)/(d.y+nx*d.x+nz*d.z);
    }
    V n=unit(vec(float(nx),1,float(nz)));
    const float c=-dot3(n,d),eta=1.f/1.333f;
    V r=mirror?d+n*(2*c):d*eta+n*(eta*c-std::sqrt(1.f-eta*eta*(1-c*c)));
    return four(r,mirror?-float(t):float(t));
}
static V position(const Film& f,float x,float y,F4 hit) {
    return read3(f.c)+incident(f,x,y,W,H)*std::abs(hit.w);
}
static void trial(bool mirror,bool sky,float scale,float height=2.f,int mode=1) {
    Film f=film(.005f,.1875f,.637f),p=film(0,.75f,.17f);
    f.c[1]=p.c[1]=height;
    std::vector<F4> a(W*H), b(a.size());
    std::vector<PixelInfo> pixels(a.size());
    const float eta=mirror?1.f:1.f/1.333f;
    const Map m{a.data(),b.data(),pixels.data(),0,0,W,H,f,p,mode};
    for(int y=0;y<H;++y) for(int x=0;x<W;++x) {
        const int i=y*W+x;
        a[i]=lake(f,x+f.jx,y+f.jy,.020f,mirror,scale);
        b[i]=lake(p,x+p.jx,y+p.jy,0,mirror,scale);
        pixels[i].virtualScale=eta;
    }
    int total=0,count=0;
    double before=0,after=0,accepted=0;
    for(int y=6;y<H-6;y+=2) for(int x=6;x<W-6;x+=2) {
        const F4 r=a[y*W+x];
        const float u=x+f.jx,v=y+f.jy;
        const V o=position(f,u,v,r),n=color3(r);
        const float d=sky?0.f:((mirror?5.f:-4.f)-o.y)/n.y;
        const V target=o+n*d;
        const V ray=incident(f,u,v,W,H);
        const V apparent=read3(f.c)+ray*(std::abs(r.w)+eta*d);
        const V rel=apparent-read3(p.c);
        const float z=dot3(rel,read3(p.c+3));
        float px=sky?u:(.5f+.5f*dot3(rel,read3(p.c+6))/(z*p.c[12]*p.c[13]))*W;
        float py=sky?v:(.5f+.5f*dot3(rel,read3(p.c+9))/(z*p.c[12]))*H;
        auto error=[&] {
            F4 e=lake(p,px,py,0,mirror,scale);
            V o2=position(p,px,py,e);
            V miss=sky?color3(e)-n:color3(e)-unit(target-o2);
            return dot3(miss,miss)*std::pow(.5*H/p.c[12],2);
        };
        const double old=error();
        bool ok=match(m,x,y,z,px,py);
        const double e=error();
        require(std::isfinite(e),"finite optical motion");
        before+=old; after+=e; ++total;
        if(ok) { ++count; accepted+=e; }
        else require(e==old,"failed projection keeps virtual motion");
    }
    std::printf("%s %.1fx: accepted %d/%d, previous optical residual RMS %.6f -> %.6f px, valid %.6f px\n",
        sky?"sky":mirror?"reflection":"transmission",scale,count,total,sqrt(before/total),sqrt(after/total),sqrt(accepted/count));
    require(count>.7*total && after<.12*before && sqrt(accepted/count)<.04,"coherent correspondence");
    std::fill(b.begin(),b.end(),F4{});
    float x=50.25f,y=64.87f;
    require(!match(m,50,64,20.f,x,y) && x==50.25f && y==64.87f,"disocclusion");
    Target g{{0,0,0},{0,1,0},-2.f,true};
    std::fill(b.begin(),b.end(),F4{0,1,0,-2});
    float du,dv;
    require(!step(m,g,x,y,du,dv),"singular neighbourhood");
    require(!step(m,g,-1.f,y,du,dv),"border");
    g.t=2.f;
    require(!step(m,g,x,y,du,dv),"different branch");
}
int main() {
    trial(false,false,1.f);
    trial(true,false,.4f);
    trial(true,true,.32f);
    // Wide footprints on a resolved swell need optical parallax too.
    trial(false,false,1.f,20.f,2);
    trial(true,false,.4f,20.f,3);
    std::puts("PASS finite and infinite optical motion, jitter, disocclusion and singular fallback");
}
