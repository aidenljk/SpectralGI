#pragma once

// Live RGB direct lighting. Choose the number of candidates from the
// cell, before drawing an emitter. The chosen set still uses the actual
// emitter PDFs, including projection through glass and water. A rejected
// set has zero contribution. The other sets carry the reciprocal chance.
namespace lampBudget {
struct Plan { int count; float chance; };
SG bool run(Plan p,unsigned seed) {
    if(p.chance>=1.f) return true;
    // Separate the decision from the stream used inside the reservoir.
    unsigned gate=hash32(seed^0x81c3b79du);
    return random01(gate)<p.chance;
}

SG Plan plan(unsigned control,bool one,float incident,float sky) {
    // The reference path uses control 0. Also preserve the existing
    // estimator when no finite pilot value is available.
    if(!control || !(incident>=0.f && incident<1.e30f)) return {one?1:4,1.f};
    const float strength=incident/(incident+.035f+3.f*sky);
    const int count=one || strength<.38f?1:4;
    if(control<2) return {count,1.f};
    const float floor=control==2?.20f:.065f;
    const float chance=floor+(1.f-floor)*clampf(strength*(control==2?2.f:1.f),0.f,1.f);
    return {count,chance};
}
} // namespace lampBudget
