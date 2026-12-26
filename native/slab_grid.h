#pragma once

// Geometric grid shared by chart construction and the offline calibration.
// The change from near-ballistic escape to diffusion is fastest in thin ice.
namespace diffusion {
namespace ice_grid {
constexpr float layers[]{1.f,1.25f,1.5f,2.f,3.f,4.f,5.f,6.f,8.f,10.f,12.f,16.f};
constexpr int count=sizeof(layers)/sizeof(layers[0]);
constexpr int bands[]{450,540,590,640,690};
constexpr int width=sizeof(bands)/sizeof(bands[0]);

// Zero is reserved for the original surface profile. Each block of rows
// ends with a duplicate to simplify interpolation at the thick endpoint.
inline float row(bool packed,float height) {
    const float depth=height*16.f;
    int j=0;
    while(j<count-2 && depth>layers[j+1]) ++j;
    const float a=(depth-layers[j])/(layers[j+1]-layers[j]);
    return float(1+(packed?count+1:0)+j)+(a<0.f?0.f:a>1.f?1.f:a);
}
}
}
