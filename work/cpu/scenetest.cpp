#include "../../outputs/SpectralGI/native/shared.h"
#include "../../outputs/SpectralGI/native/optics.cuh"
static Params params;
#include "../../outputs/SpectralGI/native/scene.cuh"
#include <cstdio>
int main() { V d=rayDirection(params.camera,1.f,1.f); std::printf("%f %f\n", d.x, skyRadiance(vec(0,1,0)).y); return 0; }
