// Double precision hemispheres, independent of the boundary LUT quadrature.
// Compile as C++17. No GPU or resource pack is required.
#include "../../native/bsdf.cuh"
#include <array>
#include <cstdio>
#include <cstdlib>

static void check(bool ok,const char* what) {
    if(!ok) { std::fprintf(stderr,"FAIL %s\n",what); std::exit(1); }
}
static V direction(float z,float angle) {
    const float r=sqrtf(sat(1.f-z*z));
    return vec(r*cosf(angle),r*sinf(angle),z);
}
static Bsdf make(float alpha,float f0,float rho,bool rough,V wo) {
    Bsdf m{};
    m.ng=m.ns=vec(0,0,1);
    m.alpha=alpha;
    m.diffuse=gray(rho);
    m.f0=gray(f0);
    m.granular=rough;
    m.pSpec=specularProbability(m,wo.z,wo);
    return m;
}

// Integrate the specular term over a stratified set of *visible normals*.
// Divide out D analytically so even a nearly smooth boundary is resolved.
static double gloss(const Bsdf& m,V wo) {
    double total=0;
    constexpr unsigned n=1<<15;
    const double a=m.alpha, c=wo.z;
    const double f=std::sqrt(m.f0.x),eta=(1.+f)/(1.-f);
    const double sv=std::hypot(c,a*std::sqrt(1.-c*c));
    for(unsigned i=0;i<n;++i) {
        const V h=sampleVisibleNormal(wo,m.alpha,(i+.5f)/n,((i*27781u)&(n-1))/(float)n);
        const double v=dot3(wo,h),l=2.*h.z*v-c;
        if(l<=0.) continue;
        const double q=std::sqrt(eta*eta-1.+v*v);
        const double fs=(v-q)/(v+q),fp=(v*eta*eta-q)/(v*eta*eta+q);
        const double F=m.granular?.5*(fs*fs+fp*fp):m.f0.x+(1.-m.f0.x)*std::pow(1.-v,5.);
        const double sl=std::hypot(l,a*std::sqrt(std::max(0.,1.-l*l)));
        total+=F*l*(sv+c)/(l*sv+c*sl);
    }
    return total/n;
}
static double diffuse(Bsdf m,V wo) {
    // Polynomial change of variable resolves the grazing retroreflection.
    double sum=0;
    // Each half of the azimuthal lobe is affine in cos(phi). Its
    // conditional mean is +/-2/pi. These two samples integrate it exactly.
    constexpr unsigned n=768,angles=2;
    for(unsigned i=0;i<n;++i) {
        const double u=(i+.5)/n;
        const float nl=float(u*u);
        for(unsigned j=0;j<angles;++j) {
            const V wi=direction(nl,acosf((j?-2.f:2.f)/PI));
            const auto e=evalBsdf(m,wo,wi);
            check(e.diffuse.x>=0 && e.pdf>0 && std::isfinite(e.value.x),"positive support");
            sum+=e.diffuse.x*2.*u;
        }
    }
    return sum*(2.*3.141592653589793/(n*angles));
}

// Integrate the two conditional branches, including their actual
// probabilities. Resolve the sharp interface separately by VNDF.
static void spatialBoundary() {
    double white=0,excess=0,glint=0,angular=0;
    unsigned count=0;
    for(float f:{0.f,.04f,.12f,.5f,.8f})
    for(float a:{.002025f,.04f,.23f,.62f,1.f})
    for(float c:{.002f,.03f,.25f,.65f,.9f,1.f}) {
        const V v=direction(c,0),mirror=vec(-v.x,0.f,c);
        const Bsdf b=make(a,f,1,true,v);
        const double d=diffuse(b,v),s=gloss(b,v);
        const auto aim=evalBsdf(b,v,mirror);
        Bsdf out=b;
        out.lambertOnly=true; out.pSpec=0;
        const double start=subsurface::entry(f,a,c,f,a,1.f);
        const double response=diffuse(out,v);
        angular=std::max(angular,std::abs(response-PI*diffuseIrradianceBrdf(out,c).x));
        for(float amount:{.015f,.37f,27.f/31.f,1.f}) {
            Bsdf local=b;
            const float prob=subsurface::Travel*amount;
            const double scale=(1.-prob)*subsurface::local(local,amount);
            local.pSpec=specularProbability(local,c,v);
            const auto h=evalBsdf(local,v,mirror);
            const double specular=aim.value.x-aim.diffuse.x;
            const double residual=scale*(h.value.x-h.diffuse.x);
            glint=std::max(glint,std::abs(residual-specular)/std::max(.002,std::abs(specular)));
            const double base=diffuse(local,v);
            check(std::abs(base-d*(1.-amount))<1.e-5,"local diffuse weight");
            check(local.layer.transmission()==0.f && local.layer.snow()==0.f &&
                  local.layer.sheen()==0.f && !local.layer.grain(),"opaque local marker");
            const double sum=scale*(base+s)+prob/subsurface::Travel*start*response;
            white=std::max(white,std::abs(sum-1.));
            ++count;
        }
        for(float target:{.01f,.12f,.8f}) {
            auto other=make(1.001f-a,target,1,true,v);
            other.lambertOnly=true; other.pSpec=0;
            const double pair=subsurface::entry(f,a,c,target,other.alpha,1.f)*diffuse(other,v);
            excess=std::max(excess,pair+s-1.);
        }
    }
    std::printf("spatial boundary %u white %.7f excess %.7f glint %.8f ambient %.7f\n",
                count,white,excess,glint,angular);
    check(white<.009 && excess<.009 && angular<.005 && glint<.0001,"spatial energy and specular");
    unsigned seed=781847;
    double error=0;
    for(int i=0;i<150000;++i) {
        const V v=direction(.001f+.999f*random01(seed),0);
        const V l=direction(.001f+.999f*random01(seed),1);
        auto endpoint=[&](V w) {
            Bsdf b=make(.0021f+.9979f*random01(seed),.85f*random01(seed),.8f,true,w);
            b.exterior=i%2?3:0;
            b.lambertOnly=true; b.pSpec=0;
            b.coat=i%3==1?127:0;
            if(i%5) {
                const float z=random01(seed),phi=2.f*PI*random01(seed);
                b.ns=direction(z,phi);
            }
            return b;
        };
        auto x=endpoint(v),y=endpoint(l);
        auto score=[](const Bsdf& p,V a,const Bsdf& q,V b) {
            const float host=p.exterior?indexOf(p.exterior,1):1.f;
            const auto t=subsurface::receiver(p.ns,p.ng,a,a.z,p.alpha,p.coat!=0);
            const float k=p.coat?subsurface::filmGate(p,a.z,t,indexOf(3u,1)):1.f;
            const double e=subsurface::entry(p.f0.x,p.alpha,a.z,q.f0.x,q.alpha,host,t)*k;
            const auto r=evalBsdf(q,a,b);
            check(std::abs(r.pdf-b.z/PI)<1.e-6f && std::isfinite(r.value.x),"exit proposal");
            return e*r.value.x/b.z;
        };
        const double xy=score(x,v,y,l),yx=score(y,l,x,v);
        error=std::max(error,std::abs(xy-yx)/std::max(1.e-7,xy+yx));
    }
    std::printf("spatial boundary reciprocity %.9g\n",error);
    check(error<2.e-5,"heterogeneous endpoints");
}

// A homogeneous chart with unit spatial strength. Use actual VNDF and
// cosine proposals, splitting the film and substrate draws explicitly.
static void mappedBoundary() {
    struct Case { unsigned host,red,f0,coat; float g,minimum; };
    const Case cases[]={{0,113,10,0,.28f,.90f},{3,83,2,0,.70f,.98f},
                        {3,71,2,0,.61f,.75f},{0,112,0,255,.28f,.80f}};
    for(auto c:cases) {
        const V v=direction(c.g,0);
        const float x=c.red*(2.f/255.f)-1.f,y=1.f/255.f;
        const float f=c.f0*(1.f/255.f),a=.045f*.045f;
        auto b=make(a,f,0.f,true,v);
        b.ns=unit(vec(x,y,sqrtf(sat(1.f-x*x-y*y))));
        b.exterior=c.host; b.coat=c.coat; b.pSpec=1.f;
        Bsdf out=b;
        out.lambertOnly=true; out.pSpec=0.f; out.diffuse=gray(.9f);
        const auto t=subsurface::receiver(b.ns,b.ng,v,c.g,a,c.coat!=0);
        const float host=c.host?indexOf(c.host,1):1.f;
        const float film=c.coat?subsurface::filmGate(b,c.g,t,indexOf(3u,1)):1.f;
        const double start=subsurface::entry(f,a,c.g,f,a,host,t)*film;
        double sum=0;
        constexpr unsigned n=1u<<15;
        for(unsigned i=0;i<n;i++) {
            auto estimate=[&](const Bsdf& m,float u) {
                V l{};
                if(!sampleBsdfAt(m,v,l,u,(i+.5f)/n,((i*27781u)&(n-1))/(float)n)) return 0.;
                const auto e=evalBsdf(m,v,l);
                check(e.value.x>=0.f && (!e.value.x || e.pdf>0.f),"mapped proposal");
                return e.value.x?double(e.value.x)/e.pdf:0.;
            };
            const double p=coatShare(b);
            sum+=start*estimate(out,.5f)+(1.-p)*estimate(b,.99f);
            if(p>0.) sum+=p*estimate(b,0.f);
        }
        std::printf("mapped boundary host %u red %u coat %u total %.7f\n",c.host,c.red,c.coat,sum/n);
        check(sum/n<1.009 && sum/n>c.minimum,"mapped energy or clipped reflection");
    }
}

int main() {
    spatialBoundary();
    mappedBoundary();
    double worst=0,oldWorst=0,over=0,integral=0;
    unsigned count=0;
    for(float f:{0.f,.008f,.04f,.09f,.25f,.8f})
    for(float a:{.002025f,.02f,.09f,.25f,.53f,.85f,1.f})
    for(float c:{.002f,.015f,.08f,.23f,.57f,.9f,1.f}) {
        const V wo=direction(c,0);
        const Bsdf m=make(a,f,1,true,wo),old=make(a,f,1,false,wo);
        const double d=diffuse(m,wo), g=gloss(m,wo),sum=d+g,previous=gloss(old,wo)+diffuse(old,wo);
        const double expected=PI*diffuseIrradianceBrdf(m,c).x;
        integral=std::max(integral,std::abs(d-expected));
        worst=std::max(worst,std::abs(sum-1.));
        oldWorst=std::max(oldWorst,std::abs(previous-1.));
        over=std::max(over,diffuse(make(a,f,.9f,true,wo),wo)+g);
        if(std::abs(sum-1.)>.008 || (f==.04f && a==.85f))
            std::printf("f0 %.4g alpha %.5f view %.3f old %.6f new %.6f diffuse %.6f\n",f,a,c,previous,sum,d);
        ++count;
    }
    std::printf("furnaces %u previous max %.6f current %.6f capped max %.6f directional %.6f\n",
                count,oldWorst,worst,over,integral);
    check(worst<.009 && over<1.001 && integral<.006,"energy balance");
    double rel=0,base=0,leak=0;
    unsigned seed=9731;
    for(int i=0;i<250000;++i) {
        const V wo=direction(.002f+.998f*random01(seed),random01(seed)*2*PI);
        const V wi=direction(.002f+.998f*random01(seed),random01(seed)*2*PI);
        const float r=.045f+.955f*random01(seed);
        Bsdf m=make(r*r,.9f*random01(seed),random01(seed),true,wo);
        const auto e=evalBsdf(m,wo,wi),rev=evalBsdf(m,wi,wo);
        const double f=e.diffuse.x/wi.z,b=rev.diffuse.x/wo.z;
        rel=std::max(rel,std::abs(f-b)/std::max(1.e-6,f+b));
        m.reuseBase=true;
        const auto ab=evalBsdf(m,wo,wi);
        const auto other=direction(.002f+.998f*random01(seed),random01(seed)*2*PI);
        const auto cd=evalBsdf(m,other,wi);
        check(ab.value.x==e.value.x && ab.pdf==e.pdf && ab.diffuse.x>=0,"partition invariance");
        leak=std::max(leak,double(ab.diffuse.x-e.diffuse.x));
        base=std::max(base,std::abs(double(ab.diffuse.x)/coupling(wo.z)-double(cd.diffuse.x)/coupling(other.z)));
    }
    std::printf("relative reciprocity %.8g, excess base %.8g, reconnection %.8g\n",rel,leak,base);
    check(rel<.00005 && leak<1.e-6 && base<1.e-6,"reciprocity and GI");
    const V wo=direction(.15f,0);
    const auto matched=make(1.f,0.f,.6f,true,wo);
    const double back=evalBsdf(matched,wo,wo).diffuse.x;
    const double forward=evalBsdf(matched,wo,direction(.15f,PI)).diffuse.x;
    check(back>3*forward && forward>0.,"retroreflection");
    std::printf("matched back %.7f forward %.7f\n",back,forward);
    std::puts("PASS layered diffuse BRDF");
}
