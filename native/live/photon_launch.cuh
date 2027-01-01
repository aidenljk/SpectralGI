#pragma once
#include "../optics.cuh"

// Launch importance on the horizontal photon square. The launch indices
// partition each axis, including the shoulders. A ray represents the area
// pitchX*pitchZ even when an integer allocation rounds up on just one side.
namespace photonLaunch {
struct Stratum { float offset, pitch; };

// A two-block error in receiver height moves the launch position by
// 2*cot(elevation). Fade to uniform sampling before this shift can
// exceed the core radius, as it often does near sunrise/sunset.
SG float strength(float sunY) {
    const float drift=2.f*sqrtf(fmaxf(0.f,1.f-sunY*sunY))/fmaxf(.025f,sunY);
    const float t=sat((5.f-drift)/3.f);
    return t*t*(3.f-2.f*t);
}

// Use the existing view of the water surface, in camera coordinates.
// A high camera sees the sun pattern over a much wider area. Restore
// uniform coverage between one and one-and-a-half core radii away.
SG float proximity(float verticalDistance) {
    const float t=sat((7.5f-verticalDistance)*.4f);
    return t*t*(3.f-2.f*t);
}

SG float waterFocus(const SurfaceGrid& g,float y,V focus) {
    if(!g.columns || g.levels==SurfaceGrid::Dry) return 0.f;
    float height=fabsf(y-g.pool);
    if(g.levels==SurfaceGrid::Mixed) {
        // On terraces also consider water directly under the target.
        const int p=columnAt(g,focus);
        if(p>=0) height=fminf(height,fabsf(y-g.columns[p].water));
    }
    return proximity(height);
}

// A 10-block core at 1.9x linear density occupies about 53% of
// each 36-block axis. The closest shoulder still has at least six
// blocks because floor(eye + 2*f) - floor(eye + 9*f) is in [-7,7].
SG Stratum sample(int i,int n,float jitter,float focus,float span,float amount) {
    constexpr float width=10.f;
    if(n<128 || amount<=0.f) return {((i+jitter)/n-.5f)*span,span/n};
    const float density=1.f+.9f*amount;
    const float outer=span-width;
    const float start=clampf(focus+.5f*outer,1.f,outer-1.f);
    const int core=int(n*width*density/span+.5f);
    const int rest=n-core;
    const int left=int(clampf(rest*start/outer+.5f,1.f,float(rest-1)));
    float base=0.f,pitch;
    if(i<left) pitch=start/left;
    else if(i<left+core) {
        i-=left;
        base=start;
        pitch=width/core;
    } else {
        i-=left+core;
        base=start+width;
        pitch=(outer-start)/(rest-left);
    }
    return {base+(i+jitter)*pitch-.5f*span,pitch};
}
} // namespace photonLaunch
