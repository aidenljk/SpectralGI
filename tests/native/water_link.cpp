// Check Snell, reversal, and the full surface-area -> solid-angle Jacobian.
#include "../../native/water_link.cuh"
#include <cstdio>
#include <cstdlib>

static void check(bool ok,const char* what) {
    if(!ok) { std::fprintf(stderr,"FAIL %s\n",what); std::exit(1); }
}
struct D { double x,y,z; };
static D reference(V p,V q,double n) {
    const double dx=double(q.x)-p.x,dz=double(q.z)-p.z,reach=sqrt(dx*dx+dz*dz);
    const double air=std::max(p.y,q.y),water=-std::min(p.y,q.y);
    double a=0,b=reach/air;
    for(int i=0;i<60;i++) {
        double t=(a+b)*.5;
        if(t*(air+water/sqrt(n*n+(n*n-1.)*t*t))<reach) a=t;
        else b=t;
    }
    const double t=.5*(a+b),s=t/sqrt(1.+t*t)/(p.y<0?n:1.);
    return {dx*s/std::max(1.e-14,reach),(p.y<0?1.:-1.)*sqrt(std::max(0.,1.-s*s)),dz*s/std::max(1.e-14,reach)};
}
static D sub(D a,D b) { return {a.x-b.x,a.y-b.y,a.z-b.z}; }
static D cross(D a,D b) { return {a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x}; }
static double norm(D v) { return sqrt(v.x*v.x+v.y*v.y+v.z*v.z); }
static double distance(V a,D b) { return norm(sub({a.x,a.y,a.z},b)); }
static double delta(V a,V b) { V d=a-b; return sqrt(dot3(d,d)); }
int main() {
    double e=0,angle=0;
    unsigned seed=5678765;
    constexpr int cases=40000;
    for(int i=0;i<cases;i++) {
        const float h=.003f+exp2f(-6.f+13.f*random01(seed)),d=.003f+exp2f(-6.f+12.f*random01(seed));
        const float s=exp2f(-6.f+13.f*random01(seed));
        const float n=1.25f+.30f*random01(seed);
        V p=vec(0.f,h,0.f),q=vec(.6f*s,-d,.8f*s);
        if(i&1) std::swap(p,q);
        const auto r=waterLink::solve(p,q,0.f,n),v=waterLink::solve(q,p,0.f,n);
        check(delta(r.start,-v.end)<.00001 && delta(r.end,-v.start)<.00001,"reverse path");
        check(fabsf(r.spread*r.transmission/v.spread-(1.f-solveInterface(
              r.start,vec(0,p.y<0?-1:1,0),p.y<0?n:1,p.y<0?1:n).fresnel))<.01f,"etendue");
        angle=std::max(angle,distance(r.start,reference(p,q,n)));
        // Differentiate w.r.t. a small horizontal light patch. Avoid the
        // numerically unresolved grazing cases in the difference test.
        if(std::abs(r.end.y)<.04 || std::abs(r.start.y)<.04) continue;
        const float step=.00015f*(h+d+s);
        V xp=q+vec(step,0,0),xm=q-vec(step,0,0),zp=q+vec(0,0,step),zm=q-vec(0,0,step);
        auto u=sub(reference(p,xp,n),reference(p,xm,n)),w=sub(reference(p,zp,n),reference(p,zm,n));
        const double jac=norm(cross(u,w))/((xp.x-xm.x)*(zp.z-zm.z));
        e=std::max(e,std::abs(r.spread*std::abs(r.end.y)/jac-1.));
    }
    // The air layer can be much thinner than the water. A short, fixed
    // Newton solve fails at the transition between the two starting bounds.
    for(int i=0;i<cases;i++) {
        const float h=.00051f+exp2f(-14.f+13.f*random01(seed)),d=exp2f(-1.f+10.f*random01(seed));
        const float n=1.25f+.30f*random01(seed);
        const float reach=d/sqrtf(n*n-1.f)*(1.f+(random01(seed)-.5f)*.01f);
        const V p=vec(0,h,0),q=vec(reach,-d,0);
        const auto r=waterLink::solve(p,q,0.f,n);
        check(r.spread>0.f && r.transmission>0.f,"finite grazing connection");
        angle=std::max(angle,distance(r.start,reference(p,q,n)));
        angle=std::max(angle,distance(-r.end,reference(q,p,n)));
    }
    std::printf("cases %d max direction error %.8g max relative Jacobian error %.8g\n",2*cases,angle,e);
    check(angle<.00001 && e<.0003,"Snell inversion or area Jacobian");
    std::puts("PASS point connections across water");
}
