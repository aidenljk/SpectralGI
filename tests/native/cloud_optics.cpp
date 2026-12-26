// Integrate independently in radius, source azimuth and solid angle.
// No Legendre reconstruction or angular weights from the generator.
#include "../../native/phase_profiles.h"
#include "../../native/dome.cuh"
#include "../../tools/spectrum/mie.h"
#include <cassert>
#include <cstdio>

namespace {
using namespace cloudDrops;
Tables data;
IceTables ice;
CloudProfile profile;
constexpr double rad=mie::pi/180.;

void source(double nm) {
    constexpr double directions[]={0.,.5,2.,7.,59.,138.,143.,177.,180.};
    constexpr int bins=6,azimuth=8,count=bins*azimuth;
    constexpr int samples=sizeof(directions)/sizeof(double);
    double mu[samples][count]{};
    for(int i=0;i<samples;++i) {
        const double theta=directions[i]*rad;
        for(int b=0;b<bins;++b) {
            const double t=1.-double(SUN_1MC)*(b+.5)/bins;
            for(int a=0;a<azimuth;++a) {
                // Mirror the second half of the disk.
                const double phi=mie::pi*(a+.5)/azimuth;
                mu[i][b*azimuth+a]=std::cos(theta)*t+std::sin(theta)*std::sqrt(1.-t*t)*std::cos(phi);
            }
        }
    }
    double light[profiles][samples]{},total[profiles]{};
    constexpr int steps=16384;
    for(int k=0;k<steps;++k) {
        const double r=52.*(k+.5)/steps;
        const mie::Sphere sphere(2.*mie::pi*r*1000./nm,mie::index(nm));
        double weight[profiles];
        for(int j=0;j<profiles;++j) {
            weight[j]=std::pow(r,9.)*std::exp(-10.*r/effective[j]);
            total[j]+=weight[j]*sphere.scatter;
        }
        for(int i=0;i<samples;++i) {
            double values[count];
            sphere.evaluate<count>(mu[i],values);
            double sum=0.;
            for(double x:values) sum+=x;
            for(int j=0;j<profiles;++j) light[j][i]+=weight[j]*sum;
        }
    }
    double worst=0.;
    for(int j=0;j<profiles;++j) for(int i=0;i<samples;++i) {
        const double theta=directions[i]*rad;
        const auto a=angle(vec(float(std::sin(theta)),float(std::cos(theta)),0),vec(0,1,0));
        const double test=phase(data[j],a,float(nm));
        const double reference=light[j][i]/(count*total[j]);
        assert(reference>0 && test>0);
        const double diff=std::abs(test/reference-1.);
        if(diff>.006) std::printf("radius %.1f nm %.1f angle %g test %g reference %g rel %g\n",
                                  effective[j],nm,directions[i],test,reference,diff);
        worst=std::max(worst,diff);
    }
    std::printf("disc %.1f nm max relative difference %.7g\n",nm,worst);
    assert(worst<.02);
}

void check(float value,bool frozen=false) {
    if(frozen) blend(ice[0],ice[1],value,profile);
    else interpolate(data,value,profile);
    double error=0.,lo=1.,hi=0.;
    for(float nm:{360.f,392.f,490.f,556.2f,638.5f,710.f,829.95f,830.f}) {
        double mass=0.,moment=0.;
        for(int i=1;i<angles;++i) {
            const auto grid=frozen?iceDegrees:degrees;
            const double a=grid(i-1)*rad,b=grid(i)*rad;
            assert((frozen?icePosition(float(grid(i))):position(float(grid(i))))==i);
            for(int j=0;j<=2;++j) {
                const double theta=a+(b-a)*j*.5;
                const double p=phase(profile,{i-1,.5f*j},nm,frozen);
                assert(p>0 && std::isfinite(p));
                const double w=p*2*mie::pi*std::sin(theta)*(b-a)/6.*(j==1?4:1);
                mass+=w;
                moment+=std::cos(theta)*w;
            }
        }
        error=std::max(error,std::abs(mass-1.));
        lo=std::min(lo,moment);
        hi=std::max(hi,moment);
    }
    float observer=0.f;
    for(int i=0;i<angles-1;++i) {
        const Angle a{i,.39f};
        const V value=rgb(profile.neutral,a);
        V sum=gray(0.f);
        for(int k=0;k<470;++k) {
            const float nm=360.5f+k;
            sum=sum+cieXYZ(nm)*phase(profile,a,nm,frozen);
        }
        const V sensor=xyzToRgbE(sum/CIE_Y_INTEGRAL);
        for(int c=0;c<3;c++) {
            assert(component(value,c)>0.f);
            observer=std::max(observer,std::abs(component(sensor-value,c)/component(value,c)));
        }
    }
    std::printf("%s %.2f integral %.3g g=[%.6f,%.6f] observer %.3g\n",
                frozen?"ice":"radius",value,error,lo,hi,observer);
    assert(error<2.e-6 && observer<1.e-5f);
    if(frozen) assert(lo>.76 && hi<.81);
    else assert(lo>.84 && hi<.88);
}

// A smooth prism gives two angular minima. The finite source moves
// their peaks a little beyond the minima. Their dispersion differs.
void halo(double apex) {
    double worst=0.,previous=180.;
    for(float nm:{360.f,450.f,550.f,650.f,830.f}) {
        const double start=2.*std::asin(iceIndex(nm)*std::sin(.5*apex*rad))/rad-apex;
        auto at=[&](const CloudProfile& table,double deg) {
            const V dir=vec(float(std::sin(deg*rad)),float(std::cos(deg*rad)),0);
            return phase(table,angle(dir,vec(0,1,0),true),nm,true);
        };
        float peak=0.f;
        double d=0.;
        for(int i=-200;i<=200;i++) {
            const double theta=start+i*.01;
            const float value=at(ice[1],theta);
            if(value>peak) { peak=value; d=theta; }
        }
        assert(d<previous && d>start);
        assert(peak>at(ice[1],start-1.)*(apex==60.?16.f:2.4f));
        assert(peak>at(ice[0],d)*(apex==60.?2.8f:1.5f));
        previous=d;
        worst=std::max(worst,d-start);
    }
    std::printf("ice %.0f degree prism peak shift <= %.3f degrees\n",apex,worst);
    assert(worst<.5);
}
} // namespace

int main() {
    cloudDrops::expand(data);
    for(float radius:{6.f,7.25f,10.f,13.8f,14.f}) check(radius);
    for(double nm:{402.5,550.,722.5}) source(nm);
    std::puts("PASS liquid clouds");
    for(int i=0;i<wavelengths;++i) assert(iceBand(iceWavelength(i))==i);
    cloudDrops::expand(ice);
    for(float fraction:{0.f,.25f,.5f,1.f}) check(fraction,true);
    halo(60.);
    halo(90.);
    std::puts("PASS ice clouds");
}
