// Host light selection, atlas power estimates and the face-to-instance
// lookup used for reverse MIS. The table owns no geometry.
#include "renderer.h"
#include "light_tree.h"

namespace sgi {

static Position areaVector(const Vertex& origin, const Vertex& a, const Vertex& b) {
    const float ax = a.x-origin.x, ay = a.y-origin.y, az = a.z-origin.z;
    const float bx = b.x-origin.x, by = b.y-origin.y, bz = b.z-origin.z;
    return {ay*bz-az*by, az*bx-ax*bz, ax*by-ay*bx};
}

static bool useLightTree() {
    static const bool treeEnabled=[]{
        const char* mode=std::getenv("SPECTRALGI_LIGHT_TREE");
        return !mode || mode[0]!='0';
    }();
    return treeEnabled;
}

void Renderer::gatherEmitter(Section& section, const Key& key, const Quad& q,
                             unsigned index, unsigned& seen) const {
    const bool everyFace=allEmitters || useLightTree();
    const auto a = areaVector(q.v[0], q.v[1], q.v[2]);
    const auto b = areaVector(q.v[0], q.v[2], q.v[3]);
    const float nx=a.x+b.x, ny=a.y+b.y, nz=a.z+b.z;
    const float length=std::sqrt(nx*nx + ny*ny + nz*nz);
    if (length < 1e-6f) return;
    // The bounded reservoir is only for legacy real-time A/B measurements.
    const unsigned limit = everyFace ? 0xffffffffu : 1024u;
    const unsigned n = ++seen;
    unsigned slot = n-1;
    if (n > limit) {
        unsigned h = n * 747796405u + 2891336453u;
        h = ((h >> ((h >> 28) + 4)) ^ h) * 277803737u;
        slot = ((h >> 22) ^ h) % n;
        if (slot >= limit) return;
    }
    LocalEmitter entry{};
    auto& e = entry.surface;
    // Block faces are rectangles: corner v0 with edges toward v1 and v3 keeps the
    // winding (front normal) of the vanilla quad.
    const double ox=key[0]*16.0, oy=keyY(key)*16.0, oz=key[2]*16.0;
    // Sampled as the two traced triangles (fluids such as lava are not parallelograms).
    const float first=0.5f*std::sqrt(a.x*a.x+a.y*a.y+a.z*a.z), second=0.5f*std::sqrt(b.x*b.x+b.y*b.y+b.z*b.z);
    if (first+second < 1e-7f) return;
    e.corner={q.v[0].x, q.v[0].y, q.v[0].z, first+second};   // section-local; rebased in selectLights
    entry.key = key;
    e.diag={q.v[2].x-q.v[0].x, q.v[2].y-q.v[0].y, q.v[2].z-q.v[0].z, first/(first+second)};
    e.uv2={q.v[2].u-q.v[0].u, q.v[2].v-q.v[0].v, 0, 0};
    e.edgeU={q.v[1].x-q.v[0].x, q.v[1].y-q.v[0].y, q.v[1].z-q.v[0].z, q.v[0].u};
    e.edgeV={q.v[3].x-q.v[0].x, q.v[3].y-q.v[0].y, q.v[3].z-q.v[0].z, q.v[0].v};
    e.uv={q.v[1].u-q.v[0].u, q.v[1].v-q.v[0].v, q.v[3].u-q.v[0].u, q.v[3].v-q.v[0].v};
    const unsigned mode=lamp::mode(q.material);
    entry.material = q.material;
    entry.quad = index;
    // Medium outside the face, written by the mod into the four vertex alpha bytes (EmitterMedia.java): all 0 = air,
    // kind 3 + the three colour bytes of the water's material word = that water; anything else (vanilla 255) unknown.
    {
        const unsigned a0=q.v[0].rgba>>24, a1=q.v[1].rgba>>24, a2=q.v[2].rgba>>24, a3=q.v[3].rgba>>24;
        if (a0==0 && a1==0 && a2==0 && a3==0) entry.outside=0u;
        else if (a0==3) entry.outside=3u|(a1<<8)|(a2<<16)|(a3<<24);
        else entry.outside=0xffffffffu;
    }
    entry.cx=ox; entry.cy=oy; entry.cz=oz;
    entry.minU=entry.maxU=q.v[0].u;
    entry.minV=entry.maxV=q.v[0].v;
    entry.flatTint=true;
    unsigned tint=q.v[0].rgba;
    for (const auto& v : q.v) {
        if(mode!=lamp::Uniform && ((q.v[0].rgba^v.rgba)&0xffffffu)) {
            // Only a selection proxy. A black corner cannot rule out
            // emission on the other triangle. Keep all RGB maxima.
            entry.flatTint=false;
            for (unsigned mask : {0xffu,0xff00u,0xff0000u})
                tint=(tint&~mask)|std::max(tint&mask,v.rgba&mask);
        }
        entry.cx+=0.25f*v.x; entry.cy+=0.25f*v.y; entry.cz+=0.25f*v.z;
        entry.minU=std::min(entry.minU, v.u); entry.maxU=std::max(entry.maxU, v.u);
        entry.minV=std::min(entry.minV, v.v); entry.maxV=std::max(entry.maxV, v.v);
    }
    float tintBits;
    std::memcpy(&tintBits,&tint,sizeof(float));
    e.info={encodedEmission(q.material),float(mode),tintBits,0};
    if (slot == section.lights.size()) section.lights.push_back(entry);
    else section.lights[slot] = entry;
}

void Renderer::selectLights(const CameraBlock& camera) {
    const float lightRange=display.lightRange;
    Key cell{};
    for (int a=0;a<3;++a) cell[a]=int(std::floor(camera[a]/8));
    if (!lightsDirty && cell == nearLightCell && lightRange == lightRangeUsed) return;
    lightRangeUsed=lightRange;
    struct Candidate { float distance; const LocalEmitter* light; unsigned instance; };
    std::vector<Candidate> found;
    // Lamps of the whole traced region (lightRange from NativeBridge.tiers; 48 blocks at least and by default, light grid
    // level 1 at most). Within this domain every face has positive probability, even in a dense scene.
    const float range=std::clamp(lightRange,48.f,float(LIGHT_GRID/2*LIGHT_CELL*LIGHT_COARSE)-16.f);
    // This table is cached for an entire eight-block cell. Use that
    // cell's centre and the union of all its camera boxes, including
    // corners of the square trace. Otherwise loading the same view
    // from opposite directions could change the set of visible lamps.
    const double eyeX=cell[0]*8.+4.+originX, eyeY=cell[1]*8.+4., eyeZ=cell[2]*8.+4.+originZ;
    for (const auto& [key, section] : sections) {
        if (section.lights.empty()) continue;
        // An entity batch can span multiple sections. Its storage key
        // does not bound its vertices. Cull by the actual world position.
        for (const auto& l : section.lights) {
            const double x=l.cx-eyeX, y=l.cy-eyeY, z=l.cz-eyeZ;
            float squared=x*x+y*y+z*z;
            if (allEmitters || std::max({std::abs(x),std::abs(y),std::abs(z)})<=range+4. || key[1]==STRIKE_KEY_Y)
                found.push_back({squared,&l,section.instance});
        }
    }
    // The old nearest-face cap is retained for paired measurements.
    if (!useLightTree() && !allEmitters && found.size() > maxEmitters) {
        std::nth_element(found.begin(),found.begin()+maxEmitters,found.end(),
                         [](const Candidate& a, const Candidate& b) { return a.distance < b.distance; });
        found.resize(maxEmitters);
    }
    std::vector<Emitter> list;
    list.reserve(found.size());
    const int rows=atlasUvRows>0?atlasUvRows:atlasHeight;
    const bool pbr=pbrWidth==atlasWidth && pbrHeight==atlasHeight && materials;
    const lightProfile::Atlas map{atlasWidth,atlasHeight,rows,cpuAtlas.data(),nullptr,pbr?&materials->spec:nullptr};
    lightProfile::Cache cache;
    static const bool restrictFaces=[] {
        const auto* flag=std::getenv("SPECTRALGI_EMITTER_CROP");
        return !flag || flag[0]!='0';
    }();
    for (const auto& c : found) {
        const auto& src=*c.light;
        auto e=src.surface;
        unsigned tint;
        std::memcpy(&tint,&e.info.z,sizeof(tint));
        const unsigned mode=unsigned(e.info.y);
        const float weight=e.corner.w*e.info.x;
        if(mode==lamp::Uniform) {
            e.info.w=weight*lightProfile::tintLuma(tint);
        } else {
            const lightProfile::Bounds uv{src.minU,src.minV,src.maxU,src.maxV};
            const auto& p=cache.get(map,uv,mode,tint);
            // Keep total power independent of the sampling rectangle. A
            // changed rectangle must affect the forward AND reverse area
            // densities, never the emitted radiance or quad identity.
            e.info.w=weight*p.mean;
            if(p.exact && (mode&lamp::Cutout)) {
                const bool fixed=lampPatches.watch(p.pixels);
                if(fixed && restrictFaces && src.flatTint && p.mean>0.f && !(p.light==uv) &&
                   !lightProfile::compact(e,p.light))
                    lightProfile::cameraHead(e,map,uv,p.light);
                // A blinking sprite can be black when the list is built.
                // Give an animated cutout at least one white texel's
                // proposal weight (capped for small UVs). Its actual
                // emission is still evaluated at sample time.
                if(!fixed) {
                    const auto& r=p.pixels;
                    const int n=(r.x1-r.x0)*(r.y1-r.y0);
                    e.info.w=weight*std::max(p.mean,1.f/std::max(n,256));
                }
            }
        }
        e.corner.x=float(c.light->key[0]*16.0-originX+e.corner.x);
        e.corner.y=float(keyY(c.light->key)*16.0+e.corner.y);
        e.corner.z=float(c.light->key[2]*16.0-originZ+e.corner.z);
        float instance, quad, outside;
        std::memcpy(&instance, &c.instance, sizeof(float));
        std::memcpy(&quad, &c.light->quad, sizeof(float));
        std::memcpy(&outside, &c.light->outside, sizeof(float));       // medium a light path starts in (bdpt.cuh)
        e.ident={instance, quad, outside, src.flatTint?0.f:1.f};
        list.push_back(e);
    }
    for (int a=0;a<3;++a) lightOrigin[a]=int(std::floor((cell[a]*8.+4.)/LIGHT_CELL))-LIGHT_GRID/2;
    lightGridDirty=true;
    groupedLights=useLightTree() && list.size()>LIGHT_SLOTS;
    LightTree tree(list,groupedLights);
    upload(emitterTable,list.data(),list.size()*sizeof(Emitter));
    if (allEmitters || spectralActive || groupedLights) {
        float power=0.f;
        auto cdf=emitterDistribution(list,&power);
        if (!cdf.empty()) {
            if (groupedLights) {
                tree.setMass(cdf,allEmitters?1.f:power);
                upload(lightNodes,tree.nodes.data(),tree.nodes.size()*sizeof(LightNode));
                indexLightDistribution(cdf);
            }
            upload(emitterCdf,cdf.data(),cdf.size()*sizeof(unsigned));
        }
    }
    // Direct camera images must find their paired proposal even in
    // a small room that uses the simple (ungrouped) local light grid.
    if (!list.empty() || allEmitters) {
        unsigned size=1; while (size<2*list.size()+2) size<<=1;
        // slots of (instance + 1, quad, index + 1): the full instance and quad ids (a packed key aliased after 4096 instances)
        std::vector<unsigned> table(3*size,0u);
        for (size_t i=0;i<list.size();++i) {
            unsigned inst, quad; std::memcpy(&inst,&list[i].ident.x,4); std::memcpy(&quad,&list[i].ident.y,4);
            unsigned x=inst*0x9e3779b9u^quad; x^=x>>16; x*=0x7feb352dU; x^=x>>15; x*=0x846ca68bU; x^=x>>16;
            unsigned slot=x&(size-1);
            while (table[3*slot]) slot=(slot+1)&(size-1);
            table[3*slot]=inst+1u; table[3*slot+1]=quad; table[3*slot+2]=unsigned(i)+1u;
        }
        upload(emitterHash,table.data(),table.size()*sizeof(unsigned));
        emitterMask=size-1;
        if (allEmitters) emitterHost=list;
    }
    emitterCount=static_cast<int>(list.size());
    nearLightCell=cell;
    lightsDirty=false;
    ++lightTableVersion;
    restirPrevOk=false;          // ReSTIR reservoirs name emitters by their index in this table
}

} // namespace sgi
