#pragma once
// Response to a moving surface pressure in a finite reflecting basin.
// The source is pressure / (water density * gravity) in metres. Duhamel's
// integral is evaluated at the requested instant, never marched in time.
// See docs/water.md for the physical model and its limits.
#include "shore_graph.h"
#include <cstdint>
#include <cstring>

namespace weather::ripples {
// Gaussian pressure and entrained air share the same compact support.
// MinGW computes expf via the double libm routine for every contributing
// cell. Reduce the argument exactly on a binary grid. For |r| <= 1/64,
// the sixth-degree Taylor remainder is below 4.6e-17 in absolute value.
inline float hullGaussian(float q) {
    if(!(q>=0.f && q<8.f)) return std::exp(-q);
    static const auto base=[] {
        std::array<double,512> value{};
        for(int i=0;i<512;++i) value[i]=std::exp(-i/64.);
        return value;
    }();
    const int i=int(q*64.f);
    const double r=i/64.-q;
    const double factor=1.+r*(1.+r*(.5+r*(1./6+r*(1./24+r*(1./120+r*(1./720))))));
    const double v=base[i]*factor;
    // The result is always normal in binary32. Near a rounding midpoint,
    // leave the choice of the last bit to the original library function.
    std::uint64_t bits;
    std::memcpy(&bits,&v,sizeof(bits));
    // Converting 53 significant bits to 24 discards 29 low bits.
    constexpr std::uint32_t half=1u<<28;
    if(((std::uint32_t(bits)-half+16u)&(2*half-1u))<=32u) return std::exp(-q);
    return float(v);
}

struct HullResponse {
    static constexpr int degree=72, samples=128, intervals=42;
    static constexpr double step=.05;
    using Basis=Modes<HULL_RATE,degree,samples>;
    using Series=Basis::Series;
    struct Row { Series value,derivative; };
    std::array<Row,intervals+1> table{};
    float depth,reference;

    HullResponse(float h,float base):depth(h),reference(base) {
        // A mode on a locally uniform part of the wet graph has
        // eigenvalue conductivity(h) * k^2. Undo that factor at the
        // source before applying finite-depth dispersion. In uniform
        // water this recovers the exact modal kernel at every frequency.
        const double stretch=1./std::sqrt(Dispersion::conductivity(h,base));
        static const Basis basis;
        double omega[samples],gain[samples],decay[samples];
        for(int j=0;j<samples;j++) {
            const double k=basis.k[j]*stretch;
            omega[j]=std::sqrt(Dispersion::omega2(k,h));
            gain[j]=-9.80665*k*std::tanh(k*h);
            decay[j]=.34+.003*k*k;
        }
        for(int i=0;i<=intervals;i++) {
            double v[samples],d[samples];
            for(int j=0;j<samples;j++) {
                const double t=i*step, a=gain[j]*std::exp(-decay[j]*t);
                v[j]=a*std::sin(omega[j]*t)/omega[j];
                d[j]=step*(a*std::cos(omega[j]*t)-decay[j]*v[j]);
            }
            // Every row including its derivative annihilates the DC mode.
            basis.project(table[i].value,v,0);
            basis.project(table[i].derivative,d,0);
        }
    }

    // Local cubic Hermite interpolation in age. Each pressure footprint
    // contributes to the same vector-valued polynomial coefficients.
    int filter(Series& c,float time) const {
        const float u=time*float(1./step);
        const int i=std::min(int(u),intervals-1);
        const float t=u-i, e=t*t*(3.f-2.f*t), a=t*(1.f-t)*(1.f-t), b=t*t*(t-1.f);
        const Row& lo=table[i];
        const Row& hi=table[i+1];
        int last=0;
        for(int p=0;p<=degree;p++) {
            c[p]=(1.f-e)*lo.value[p]+e*hi.value[p]+a*lo.derivative[p]+b*hi.derivative[p];
            if(std::abs(c[p])>2.e-6f) last=p;
        }
        // The source is extended, so even a small DC bias is visible
        // beside a long bank. Preserve the zero after trimming the tail.
        double sum=0;
        for(int p=0;p<=last;p++) sum+=c[p];
        c[0]-=float(sum);
        return last;
    }
};

struct HullPath {
    static constexpr float lifetime=2.1f;
    using Point=std::array<float,2>;
    std::array<Point,HULL_POINTS> positions{};
    int size=0;
    float step=0,age=0,gain=0,level=0;

    bool same(const HullPath& b) const {
        return size==b.size && step==b.step && age==b.age && gain==b.gain &&
               level==b.level && positions==b.positions;
    }

    // Convert the floating origin once. Rebase the trajectory into a
    // fixed block lattice near its centre, before evaluating any curves.
    // Drop discontinuities instead of drawing wakes along a teleport.
    bool read(const float* c,const WaveField& field,const SurfaceAtlas& atlas,Basin<HULL_SIDE>& lake) {
        if(!c || c[C_HULL]<2 || c[C_HULL]>HULL_POINTS) return false;
        const int n=int(c[C_HULL]);
        step=c[C_HULL_STEP]; age=c[C_HULL_AGE]; gain=c[C_HULL_GAIN]; level=c[C_HULL_LEVEL];
        if(!(step>=.005f && step<=.3f && age>=0 && age<lifetime && gain>0 && gain<=3.f)) return false;
        const float* p=c+C_HULL_PATH;
        const float u=p[2*n-2]+field.driftX,v=p[2*n-1]+field.driftZ;
        if(!(std::abs(u)<=1.e8f && std::abs(v)<=1.e8f)) return false;
        int start=n-1;
        float x0=u,x1=u,z0=v,z1=v;
        while(start>0 && age+(n-1-start)*step<lifetime) {
            const int i=2*(start-1);
            const float dx=p[i+2]-p[i],dz=p[i+3]-p[i+1];
            if(!(dx*dx+dz*dz<=144.f*step*step)) break;
            const float x=p[i]+field.driftX,z=p[i+1]+field.driftZ;
            if(std::max(x1,x)-std::min(x0,x)>20.f || std::max(z1,z)-std::min(z0,z)>20.f) break;
            x0=std::min(x0,x); x1=std::max(x1,x);
            z0=std::min(z0,z); z1=std::max(z1,z);
            --start;
        }
        size=n-start;
        if(size<2 || (x1-x0)+(z1-z0)<.001f) return false;
        const int left=int(std::floor(.5f*(x0+x1)+.5f))-HULL_SIDE/2;
        const int top=int(std::floor(.5f*(z0+z1)+.5f))-HULL_SIDE/2;
        lake.x=field.cellX+left;
        lake.z=field.cellZ+top;
        lake.survey(atlas,int(std::floor(u))-left,int(std::floor(v))-top,level);
        if(lake.level==empty) return false;
        for(int i=0;i<size;i++) {
            const int k=2*(start+i);
            positions[i]={p[k]+field.driftX-left,p[k+1]+field.driftZ-top};
        }
        return true;
    }

    // Monotone component tangents. No overshoot into a dry cell on
    // stopping, changing direction or dwelling at a keyframe.
    Point tangent(int i) const {
        Point m{};
        for(int d=0;d<2;d++) {
            if(i==0) m[d]=positions[1][d]-positions[0][d];
            else if(i==size-1) m[d]=positions[i][d]-positions[i-1][d];
            else {
                const float u=positions[i][d]-positions[i-1][d];
                const float v=positions[i+1][d]-positions[i][d];
                if(u*v>0) m[d]=2.f*u*v/(u+v);
            }
        }
        return m;
    }

    void interpolate(Point p,Point q,Point a,Point b,float t,Point& x,Point& speed) const {
        for(int d=0;d<2;d++) {
            const float s=q[d]-p[d];
            const float l=3.f*s-2.f*a[d]-b[d],m=a[d]+b[d]-2.f*s;
            x[d]=p[d]+t*(a[d]+t*(l+t*m));
            speed[d]=(a[d]+t*(2.f*l+t*3.f*m))/step;
        }
    }

    // A parcel keeps its launch velocity when the hull turns. Query
    // the same cubic pressure trajectory at its birth time.
    bool atAge(float seconds,Point& x,Point& velocity) const {
        if(size<2 || seconds<age || seconds>=lifetime) return false;
        const float u=float(size-1)-(seconds-age)/step;
        if(!(u>=0.f)) return false;
        const int i=std::min(int(u),size-2);
        interpolate(positions[i],positions[i+1],tangent(i),tangent(i+1),u-i,x,velocity);
        return true;
    }

    template<class Fn> void integrate(Fn put) const {
        // Two-node Gauss-Legendre within each short span. Subdivide in
        // distance as well as time to resolve the narrow moving beam.
        for(int i=0;i+1<size;i++) {
            const Point p=positions[i],q=positions[i+1],a=tangent(i),b=tangent(i+1);
            const float dx=q[0]-p[0],dz=q[1]-p[1];
            const float distance=std::sqrt(dx*dx+dz*dz);
            if(distance<=.025f*step) continue;
            const int pieces=int(std::ceil(std::max(step*10.f,distance*2.5f)));
            const float inv=1.f/pieces;
            for(int j=0;j<pieces;j++) for(float xi:{.2113248654f,.7886751346f}) {
                const float t=(j+xi)*inv;
                const float time=age+step*(size-1-i-t);
                if(time>=lifetime) continue;
                const float fade=bound((lifetime-time)/.5f,0.f,1.f);
                Point x{},speed{};
                interpolate(p,q,a,b,t,x,speed);
                put(x,speed,time,.5f*step*inv*gain*fade*fade*(3.f-2.f*fade));
            }
        }
    }
};
} // namespace weather::ripples
