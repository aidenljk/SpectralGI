#include "../../native/optics.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>

// A camera can be several sections from the origin. A point strictly
// inside a path segment must stay inside after conversion to binary32.
int main() {
    int rounded=0, count=0;
    std::mt19937 gen(730);
    std::uniform_real_distribution<float> dist(.001f,1.f);
    for (float wall : {-4096.f,-1024.f,-12.63f,-1.f,0.f,1.f,67.5f,512.f,1024.f,4096.f}) {
        for (float sign : {-1.f,1.f}) {
            for (int i=0;i<12000;i++) {
                const float o=wall-sign*dist(gen)*12.f, d=sign*dist(gen);
                const double t=(double(wall)-o)/d;
                float inside=float(t);
                if (inside>=t) inside=std::nextafter(inside,0.f);
                if (fmaf(d,inside,o)==wall) ++rounded;
                const V p=onSegment(gray(o),gray(d),inside);
                assert(p.x==p.y && p.x==p.z && (wall-p.x)*sign>0.f);
                assert((p.x-o)*sign>=0.f);
                // A wall meeting a floor should keep both tangent
                // coordinates inside, but the normal component unchanged.
                const V edge=onSegment(gray(o),gray(d),inside,vec(0,1,0));
                assert(edge.x==p.x && edge.z==p.z && edge.y==o+d*inside);
                ++count;
            }
        }
    }
    assert(rounded>100000);
    const V fixed=onSegment(vec(1024,-64,0),vec(-1,1,0),0.f);
    assert(fixed.x==1024 && fixed.y==-64 && fixed.z==0);
    std::printf("PASS %d near-contact points, %d rounded to the wall without directed rounding\n",count,rounded);
}
