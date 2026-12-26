#pragma once
#include <array>
#include <cmath>
#include <vector>
#include "precipitation_field.h"

// Optional host data following the fixed camera fields. The device sees
// a climate map and a spatial hierarchy, never a variable-size camera.
namespace weather {
constexpr int Region=1, HeightLayer=2, LocalVolumes=4, SnowCoating=8, Bubbles=16, LunarSize=32;
constexpr int BubbleHeader=3;
constexpr int MaxVolumes=128, VolumeSize=7;
using FogVolume=std::array<float,VolumeSize>;

inline bool validVolume(const FogVolume& v) {
    auto axis=[](float r) { return r>=.01f && r<=4096.f; };
    return std::abs(v[0])<=1.e8f && std::abs(v[1])<=1.e6f && std::abs(v[2])<=1.e8f &&
           axis(v[3]) && axis(v[4]) && axis(v[5]) && v[6]>=0.f && v[6]<=10.f;
}

struct BubbleField {
    float falls=0.f, wake=0.f;
    std::vector<FogVolume> volumes;
    bool same(const BubbleField& b) const {
        return falls==b.falls && wake==b.wake && volumes==b.volumes;
    }
};

struct Record {
    BubbleField bubbles;
    climate::Field precipitation{};
    std::vector<FogVolume> volumes;
};
} // namespace weather
