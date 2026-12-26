#pragma once
#include <algorithm>
#include <cmath>
namespace atmosphere {
// Noise spans 0.111 periods across the deck. Three traversals of the
// turbulent field share one slower chart cycle. Pick an integer number
// of cycles per game-clock wrap so neither field jumps at the wrap.
// The clock runs in simulation seconds, independently of /time set.
inline double convectiveCycles(double thickness) {
    constexpr double day=86400.,speed=.78;
    return std::round(day*speed*.111/(3.*std::clamp(thickness,4.,512.)));
}
inline float cloudPhase(double seconds,double thickness,bool detailed) {
    if(!(seconds>0.)) return 0.f;
    if(!detailed) seconds=std::round(seconds*12.)/12.;
    const double t=std::fmod(seconds,86400.)*(1./86400.)*convectiveCycles(thickness);
    return float(t-std::floor(t));
}
} // namespace atmosphere
