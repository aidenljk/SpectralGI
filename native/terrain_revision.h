#pragma once
// Host-side identity for a live section on a streamed block atlas.
#include "panel_models.h"
#include <cstdint>
#include <functional>
#include <string_view>

namespace terrainRevision {

// A cutout in the ordinary GAS always goes through any-hit. Instanced
// panels, on the other hand, may carry UV-dependent opacity micromaps.
// Lamps, interfaces and diffusion charts have host-side UV consumers.
// Only the ordinary shading path may change without rebuilding them.
inline bool shadingOnly(const Quad& face) {
    const unsigned type=face.material&255u;
    return type==0 || (type==4 && !panelModel::isPanel(face));
}

// Like the live section cache, compare content in process. Include the
// exact float encodings, tint/contact words, material and order. Use
// fixed scratch independent of the number of loaded sections.
inline uint64_t shape(const Quad* faces,unsigned count) {
    constexpr unsigned batch=32;
    Quad block[batch];
    uint64_t h=count;
    while(count) {
        const auto n=std::min(count,batch);
        std::memcpy(block,faces,n*sizeof(Quad));
        for(unsigned i=0;i<n;i++) if(shadingOnly(block[i]))
            for(auto& vertex:block[i].v) vertex.u=vertex.v=0.f;
        const std::string_view bytes{reinterpret_cast<const char*>(block),n*sizeof(Quad)};
        h=(h^std::hash<std::string_view>{}(bytes))*1099511628211ull;
        faces+=n;
        count-=n;
    }
    return h?h:1;
}
}
