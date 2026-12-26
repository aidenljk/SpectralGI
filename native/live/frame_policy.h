#pragma once
#include <algorithm>
#include <array>
#include <cmath>

#include "../shared.h"

// Decisions shared by both denoisers. No GL, CUDA, or renderer ownership.
namespace sgi::live {
using View = std::array<float, CAMERA_FLOATS>;

constexpr int Indirect=1, Photons=2, Denoise=8, Reference=32;
constexpr int Cache=128, DirectReuse=256, IndirectReuse=512;

inline int canonicalFlags(int flags, graphics::Mask shaderMask) {
    // A continuous light or medium needs wavelength transport even for
    // direct native clients. RGB caches have no matching spectral density.
    if(shaderMask&graphics::ContinuousStages) flags|=SPECTRAL_WALK;
    if(flags&SPECTRAL_WALK) flags&=~(Photons|Cache|DirectReuse|IndirectReuse);
    // A custom roulette stage owns the first termination decision.
    if(!(flags&SPECTRAL_WALK) || (flags&Reference) || (shaderMask&(1u<<graphics::Roulette)))
        flags&=~(SPECTRAL_BALANCED|SPECTRAL_FAST);
    if(flags&SPECTRAL_FAST) flags&=~SPECTRAL_BALANCED;
    return flags;
}

struct Settings {
    int width, height, flags, bounces, grid;
    unsigned medium;
    bool dlss;
};

inline bool pulse(const View& c) {
    return c[C_FLASH]>0.f || c[C_STRIKE_POWER]>0.f;
}

inline bool sameLight(const View& a, const View& b) {
    if(a[C_FLASH]!=b[C_FLASH] || a[C_STRIKE_POWER]!=b[C_STRIKE_POWER]) return false;
    // A provider can move the channel while reusing its seed and power.
    return !pulse(a) || std::equal(a.begin()+C_STRIKE,a.begin()+C_STRIKE_SEED+1,b.begin()+C_STRIKE);
}

inline bool canReuse(const Settings& now, const Settings& last, const View& a, const View& b) {
    if(now.dlss!=last.dlss || now.grid!=last.grid || !sameLight(a,b)) return false;
    if(a[C_UNDERWATER]!=b[C_UNDERWATER] || std::abs(a[C_DAYLIGHT]-b[C_DAYLIGHT])>.15f) return false;
    // The star catalogue, diffuse night floor and lunar phase can
    // change discontinuously without moving the sun or changing the gain.
    constexpr unsigned night=STELLAR_SKY|LUNAR_PROFILE|(7u<<MOON_SHIFT);
    const auto features=unsigned(a[C_FEATURES]), previous=unsigned(b[C_FEATURES]);
    if(((features^previous)&night) && ((features|previous)&SKY_MODEL)) return false;
    // Exact accumulation cannot mix estimates from different settings.
    // The interactive preset varies bounce depth and cache use frequently.
    // Keep its reconstruction through these changes and small tint shifts.
    if((now.flags|last.flags)&Reference)
        return now.flags==last.flags && now.bounces==last.bounces && now.medium==last.medium;
    return !((now.flags^last.flags)&~Cache) && !((now.medium^last.medium)&255u);
}

struct Motion {
    bool still, turn;
};

inline Motion classify(const Settings& now, const Settings& last, const View& a, const View& b,
                       bool valid, bool sceneChanged, bool terrainChanged, bool reset, bool settle) {
    if(!valid || now.width!=last.width || now.height!=last.height) return {};
    auto same=[&](int first,int end) {
        return std::equal(a.begin()+first,a.begin()+end,b.begin()+first);
    };
    // Reference history stores scene-linear radiance. Meter compensation
    // and the display lock change only development and compensated roulette.
    if(now.flags&Reference)
        return {!sceneChanged && same(0,C_EV) && same(C_AMBIENT,CAMERA_FLOATS),false};
    // Advection, water impulses and cloud motion have independent rejection.
    const bool options=same(C_SHUTTER,C_STRIKE) && same(C_OPTIONS,C_OFFSET_X) && same(C_OFFSET_END,C_HULL)
                      && same(C_FOG,CAMERA_FLOATS);
    const bool still=!sceneChanged && options && same(0,C_TIME) && same(C_TIME+1,C_TRAVEL);
    if(!(now.flags&Denoise)) return {still,false};
    const bool fixed=settle && !(now.dlss && reset) && !terrainChanged && same(0,3)
            && same(C_RADIUS,C_TRAVEL) && options && a[C_UNDERWATER]<.5f
            && std::abs(a[C_SUN]-b[C_SUN])<.01f && std::abs(a[C_SUN+1]-b[C_SUN+1])<.01f
            && std::abs(a[C_SUN+2]-b[C_SUN+2])<.01f;
    const bool view=same(3,C_SUN);
    // Only a pure rotation has depth-independent reprojection through leaves.
    const bool turn=fixed && !view && std::abs(a[12]-b[12])<1.e-5f && std::abs(a[13]-b[13])<1.e-5f
            && std::equal(a.begin()+3,a.begin()+12,b.begin()+3,
                          [](float x,float y){ return std::abs(x-y)<.01f; });
    return {now.dlss ? fixed && view : still,turn};
}
} // namespace sgi::live
