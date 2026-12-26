// The monolithic regression build includes all entry points. Normal
// extension builds share the scene and the bidirectional primitives only.
#include "offline_device.cuh"
#include "bdpt.cuh"
#ifndef SG_SPLIT
#include "camera.cu"
#include "offline.cu"
#endif
#include "ray_queries.cuh"
