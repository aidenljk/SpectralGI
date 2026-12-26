// Derive the non-negative observer coordinates without the inverse matrix
// or any CUDA / NGX dependencies. Each row lives on the unit-sum plane.
// Cutting its RGB triangle by all 471 response half-spaces leaves a polygon.
// Project the corresponding unit vector onto the closest edge in R^3.
#include "../../native/live/reconstruction.cuh"
#include "../../native/spectrum.cuh"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <stdexcept>
#include <vector>

namespace {
using namespace reconstruction;
using Point=std::array<double,3>;
constexpr double floorWeight=.0002;
constexpr Point axes[]={{1,0,0},{0,1,0},{0,0,1}};

void expect(bool value,const char* error) {
    if(!value) throw std::runtime_error(error);
}
Point point(V v) { return {v.x,v.y,v.z}; }
V rgb(Point p) { return vec(float(p[0]),float(p[1]),float(p[2])); }
Point add(Point a,Point b,double t) { for(int i=0;i<3;i++) a[i]+=t*b[i]; return a; }
double dot(Point a,Point b) { return a[0]*b[0]+a[1]*b[1]+a[2]*b[2]; }
double distance(Point a,Point b) {
    Point d=add(a,b,-1);
    return std::sqrt(dot(d,d));
}

void cut(std::vector<Point>& polygon,Point signal) {
    const double sum=signal[0]+signal[1]+signal[2];
    expect(sum>0,"expected positive sum for a spectral response");
    std::vector<Point> out;
    for(size_t i=0;i<polygon.size();i++) {
        Point a=polygon[i],b=polygon[(i+1)%polygon.size()];
        const double da=dot(a,signal)/sum-floorWeight,db=dot(b,signal)/sum-floorWeight;
        if(da>=0) out.push_back(a);
        if((da>=0)!=(db>=0)) out.push_back(add(a,add(b,a,-1),da/(da-db)));
    }
    expect(out.size()>=3,"empty feasible polygon");
    polygon.swap(out);
}
Point closest(const std::vector<Point>& polygon,Point goal) {
    Point best=polygon.front();
    for(size_t i=0;i<polygon.size();i++) {
        const Point a=polygon[i],d=add(polygon[(i+1)%polygon.size()],a,-1);
        if(dot(d,d)<1e-23) continue;
        double t=std::clamp(dot(add(goal,a,-1),d)/dot(d,d),0.,1.);
        Point p=add(a,d,t);
        if(distance(goal,p)<distance(goal,best)) best=p;
    }
    return best;
}

double error=0;
void check(Space space,V color) {
    const V coded=encode(space,color);
    const double scale=std::max({std::abs(color.x),std::abs(color.y),std::abs(color.z),1.e-12f});
    expect(std::min({coded.x,coded.y,coded.z})>=0,"negative input to reconstruction");
    const double d=distance(point(color),point(decode(space,coded)))/scale;
    expect(d<1.e-6,"unstable round trip");
    error=std::max(d,error);
}
}

int main() {
    constexpr int spectral=SPECTRAL_WALK;
    constexpr unsigned sensor=1u<<graphics::Sensor;
    const Space normal=space(spectral,0),custom=space(spectral,sensor);
    expect(normal==Space::StandardObserver && custom==Space::CustomSensor,"sensor selection");
    expect(space(0,sensor)==Space::Rgb && space(15,0)==Space::Rgb,"RGB dispatch");
    std::vector<Point> polygon(std::begin(axes),std::end(axes));
    for(auto a:axes) {
        cut(polygon,a);
        // Custom detectors are free to return pure X, Y or Z.
        check(custom,xyzToRgbE(rgb(a)));
        for(auto mode:{Space::Rgb,normal,custom}) check(mode,rgb(a));
    }
    for(const auto v:cieObserver) cut(polygon,point(xyzToRgbE(v)));
    for(int i=0;i<3;++i) {
        Point row;
        for(int k=0;k<3;++k) row[k]=point(encode(normal,rgb(axes[k])))[i];
        const Point projected=closest(polygon,axes[i]);
        std::printf("observer %d: %.9f %.9f %.9f\n",i,projected[0],projected[1],projected[2]);
        expect(distance(row,projected)<1.e-6,"wrong observer projection");
    }
    for(int j=0;j<=470*16;++j) {
        const V c=xyzToRgbE(cieXYZ(360.f+j/16.f));
        check(normal,c);
        check(custom,c);
        const auto w=point(encode(normal,c));
        expect(*std::min_element(w.begin(),w.end())>=(floorWeight-1.e-6)*(c.x+c.y+c.z),"observer roundoff margin");
        expect(distance(point(encode(Space::Rgb,c)),point(c))==0,"RGB path modified");
    }
    for(auto mode:{normal,custom}) for(float level:{.01f,1.f,65536.f})
        expect(distance(point(encode(mode,gray(level))),point(gray(level)))<level*2e-7,"neutrality");
    std::printf("PASS reconstruction, %zu vertices, round trip %.2g\n",polygon.size(),error);
}
