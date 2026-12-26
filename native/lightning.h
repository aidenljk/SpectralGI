#pragma once
// Reconstruct a luminous channel from a compact, frozen description.
// The stroke is geometry. A camera ray, a shadow ray, a photon and a
// reflected path all see the same finite area lights. Dimensions and
// intensities below are art directions in block / scene units.
#include "shared.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <vector>

namespace weather::storm {
struct Point {
    float x,y,z;
    Point operator+(Point p) const {return {x+p.x,y+p.y,z+p.z};}
    Point operator-(Point p) const {return {x-p.x,y-p.y,z-p.z};}
    Point operator*(float a) const {return {x*a,y*a,z*a};}
    Point cross(Point p) const {return {y*p.z-z*p.y,z*p.x-x*p.z,x*p.y-y*p.x};}
    float length() const {return std::sqrt(x*x+y*y+z*z);}
    Point unit() const {return *this*(1.f/std::max(1.e-7f,length()));}
};

struct Stroke {
    unsigned state;
    std::vector<Quad> faces;
    std::array<F4,STROKE_SAMPLES> light{};

    float uniform() {
        state=state*747796405u+2891336453u;
        const unsigned x=((state>>((state>>28)+4))^state)*277803737u;
        return float((x^(x>>22))>>8)*(1.f/16777216.f);
    }

    // A regular frame along the unperturbed leader keeps the same three
    // edges shared at joints. Midpoint offsets are strictly transverse,
    // keeping the centreline monotone on its main axis.
    template<int N>
    std::array<Point,N+1> leader(Point a,Point b,float width,float power,float taper) {
        const Point delta=b-a, axis=delta.unit();
        const Point right=axis.cross(std::abs(axis.x)<.8f?Point{1,0,0}:Point{0,1,0}).unit();
        const Point forward=axis.cross(right);
        const float length=delta.length();
        std::array<Point,N+1> path;
        path[0]=a; path[N]=b;
        for(int size=N;size>1;size/=2) {
            const float scale=.207f*length*size/N;
            for(int i=0;i<N;i+=size) {
                const float angle=6.283185307f*uniform();
                const Point offset=right*std::cos(angle)+forward*std::sin(angle);
                path[i+size/2]=(path[i]+path[i+size])*.5f+offset*(scale*(.25f+.75f*uniform()));
            }
        }
        constexpr float h=.866025404f;
        const Point direction[3]={right,forward*h-right*.5f,forward*(-h)-right*.5f};
        auto corner=[&](int i,int j) {
            const Point p=path[i]+direction[j]*(width*(1.f-taper*i/N));
            // Alpha zero means air on the exterior (the emitter-medium ABI).
            return Vertex{p.x,p.y,p.z,.5f,.5f,0x00ffe1d1u};
        };
        for(int i=0;i<N;i++) {
            const int code=std::clamp(int(std::round(power*(1.f-taper*i/N))),1,8191);
            const unsigned m=5u|UNIFORM_EMITTER|(unsigned(code)<<19);
            for(int j=0;j<3;j++) {
                int k=(j+1)%3;
                faces.push_back({{corner(i,j),corner(i,k),corner(i+1,k),corner(i+1,j)},m});
            }
        }
        return path;
    }

    template<int N> void discharge(Point base,float height,float power) {
        constexpr bool fine=N>32;
        constexpr int rays=fine?8:5,steps=fine?16:8;
        constexpr float radius=fine?.049f:.068f;
        const float bearing=6.283185307f*uniform();
        const Point end=base+Point{.095f*std::cos(bearing),1.f,.095f*std::sin(bearing)}*height;
        const auto channel=leader<N>(base,end,radius,power,.12f);
        // Only the in-scattering estimate needs this quadrature. All
        // actual path vertices see the full geometry, including forks.
        // w is radiance times projected area / 4 pi for an isotropic phase.
        static_assert(N%STROKE_SAMPLES==0);
        constexpr int per=N/STROKE_SAMPLES;
        for(int i=0;i<STROKE_SAMPLES;i++) {
            Point center{};
            float length=0;
            for(int j=i*per;j<(i+1)*per;j++) {
                const float d=(channel[j]-channel[j+1]).length();
                center=center+(channel[j]+channel[j+1])*(d*.5f);
                length+=d;
            }
            center=center*(1.f/length);
            // Mean projected width of an equilateral prism (perimeter/pi).
            const float width=1.654f*radius*(1.f-.12f*(i+.5f)/STROKE_SAMPLES);
            light[i]={center.x,center.y,center.z,power*width*length*.07957747f};
        }
        // Short side leaders near the contact point remain visible even
        // when the main forks and anvil are above the field of view.
        for(int i=0;i<rays;i++) {
            const int root=fine?(i==0?5+int(3.f*uniform()):14*i+int(10.f*uniform())):
                                7+4*i+int(4.f*uniform());
            const Point from=channel[root];
            const float angle=bearing+2.39996323f*i+.62f*uniform();
            const float range=(.07f+.14f*uniform())*height;
            const float span=fine?std::min(range,.74f*(from.y-base.y)):range;
            const float extent=std::min((from.y-base.y)*.76f,span*(.6f+uniform()));
            const Point to=from+Point{span*std::cos(angle),-extent,span*std::sin(angle)};
            const auto branch=leader<steps>(from,to,radius*.5f,power*.26f,.82f);
            if(i%2==0 || (fine && i%4==1)) {
                const auto tip=branch[steps/2]+Point{-.34f*span*std::sin(angle),-.24f*extent,.34f*span*std::cos(angle)};
                leader<fine?8:2>(branch[steps/2],tip,radius*.25f,power*.085f,.8f);
            }
        }
    }
    void generate(Point base,float top,float power) {
        faces.clear();
        light={};
        if(!(power>0.f && top>=base.y+2.f)) return;
        const float height=std::min(384.f,top-base.y);
        faces.reserve(height>=48.f?912:234);
        if(height>=48.f) discharge<128>(base,height,power);
        else discharge<32>(base,height,power);
    }
};
} // namespace weather::storm
