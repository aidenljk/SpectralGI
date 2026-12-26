#pragma once
#include "../optics.cuh"

// Camera starts are ordered locally before the global queue allocation.
// Three bits encode any branch of the six-start camera. The other 15
// high bits are free even when the hit fields cache a full intersection.
namespace cameraDistance {
SG unsigned branch(unsigned bits) { return (bits>>14)&7u; }
SG unsigned pack(unsigned index,float glass) {
    // At most eight blocks inside a parallel slab. At a window seen from
    // air eta <= 1. Use fixed point in blocks, step 1/4096.
    const unsigned q=unsigned(clampf(glass*4096.f+.5f,0.f,32767.f));
    return ((index&7u)<<14)|(q<<17);
}
SG float glass(unsigned bits) { return float(bits>>17)*(1.f/4096.f); }

// A parallel interface restores the incident direction. From Snell's
// law, the lateral offset inside the plate is the incident tangent times
// eta * thickness along the inner ray. This is the virtual ray length
// used for the projection. It does not increase the air column.
SG float apparent(float thickness,float eta,bool reflected) {
    return reflected?0.f:thickness*eta;
}
}