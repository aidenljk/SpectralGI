// Exercise the actual compositor's 3x3 depth footprint without CUDA.
#include "../../native/shared.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
using std::min;
using std::max;
#define __device__
#define __forceinline__ inline
#include "../../native/live/composite_depth.cuh"
#undef __forceinline__
#undef __device__

int main() {
    PixelInfo p[9]{};
    float z[9];
    for(float distance : {128.f,999.f,1000.f,1024.f,1536.f,2048.f}) {
        assert(distance<raster::skyThreshold);
        for(int at=0;at<9;++at) {
            std::fill_n(z,9,raster::skyDepth);
            for(auto& px:p) px={};
            z[at]=distance;
            p[at].guideBase=distance;
            auto run=[&](bool sky=true){return raster::outputDepth(1,1,3,3,3,3,z,p,sky);};
            assert(run(false)==distance);
            // A clear sky pixel must not borrow the depth of a
            // transparent patch in the transition to the game mesh.
            assert(run()==(at==4?distance:raster::skyDepth));
            p[at].coverage=.995f;
            assert(run()==distance);
            z[4]=raster::skyDepth;
            if(at==4)assert(run()==raster::skyDepth);
        }
    }
    std::puts("PASS terrain depth and alpha across distant silhouettes");
}