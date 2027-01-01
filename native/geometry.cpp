// Persistent section geometry, instance assembly and material connectivity.
// Both live frames and captured scenes use the same primitive numbering.
#include "renderer.h"
#include "live/history_log.h"
#include "terrain_revision.h"
#include <functional>

namespace sgi {

void Renderer::setTerrainEdge(int x,int z,int side,const unsigned char* distance) {
    auto& next=edges[previousEdge^1u];
    if (side) upload(next.distance,distance,size_t(side)*side);
    next.x=x;
    next.z=z;
    next.side=side;
    edgePending=true;
}

std::shared_ptr<PanelAsset> Renderer::panelAsset(panelModel::Model&& model) {
    const auto range=panelCache.equal_range(model.hash);
    for (auto it=range.first;it!=range.second;++it)
        if (auto asset=it->second.lock();asset && asset->model.reproduces(model)) return asset;
    auto asset=std::make_shared<PanelAsset>();
    asset->model=std::move(model);
    const auto& faces=asset->model.faces;
    const auto count=unsigned(faces.size());
    ensureIndices(count);
    upload(asset->quads,faces.data(),faces.size()*sizeof(Quad));
    std::vector<Position> positions;
    positions.reserve(4*count);
    for (const auto& q:faces) for (const auto& v:q.v) positions.push_back({v.x,v.y,v.z});
    upload(vertices,positions.data(),positions.size()*sizeof(Position));
    static const bool bake=hostOption::integer("SPECTRALGI_PANEL_OMM_BAKE",1)!=0;
    if (!panelSubdivision || !bake || !buildPanelOpacity(*asset))
        asset->handle=triangles(count,sizeof(Position),indices.get(),OPTIX_GEOMETRY_FLAG_NONE,asset->gas);
    panelCache.emplace(asset->model.hash,asset);
    return asset;
}

// An atlas patch must be visible on the next ray, even if it changes a fully
// transparent region into a fully opaque one. Keep the GAS but select normal
// any-hit testing on every affected placement. A fresh model can bake again.
void Renderer::invalidateOpacity(int x,int y,int w,int h) {
    panelMasks.invalidate(x,y,w,h);
    if (!panelSubdivision || !panelCount) return;
    for (const auto& [hash,weak]:panelCache)
        if (auto asset=weak.lock();asset && asset->opacity && !asset->opacityDisabled &&
                asset->coverage.overlaps(x,y,w,h)) {
            asset->opacityDisabled=true;
            sceneDirty=true;
        }
}

void Renderer::instancePanels(Section& section,const Quad* data,size_t live) {
    static const int limit=std::clamp(hostOption::integer("SPECTRALGI_PANEL_INSTANCES",262144),0,1048576);
    if (!limit || live>=size_t(limit)) return;
    auto plan=panelModel::collect(data,section.count);
    if (plan.copies.empty() || live+plan.copies.size()>size_t(limit) || panelCache.size()+plan.models.size()>2048)
        return;
    std::vector<std::shared_ptr<PanelAsset>> assets;
    for (auto& model:plan.models) assets.push_back(panelAsset(std::move(model)));
    section.panels.reserve(plan.copies.size());
    for (const auto& copy:plan.copies) section.panels.push_back({copy,assets[copy.model]});
    for (unsigned i=plan.prefix;i<section.count;++i) section.surface.add(data[i]);
}

static bool nearEye(Key key,const CameraBlock& previous,double originX,double originZ) {
    float squared=0;
    for(int axis=0;axis<3;++axis) {
        const double eye=previous[axis]+(axis==0?originX:axis==2?originZ:0.0);
        const double k=axis==1?keyY(key):key[axis];
        const float d=float(std::max(0.0,std::abs(k*16.0+8.0-eye)-8.0));
        squared+=d*d;
    }
    return squared<=48.0f*48.0f;
}

void Renderer::setSection(Key key, const Quad* data, unsigned count,const landscape::Face* packed) {
    if (!count) { remove(key); return; }
    // Captures and diagnostics retain ordinary host quads. Legacy
    // program archives and uploads before loadPost use the CPU decoder.
    if(packed && (allEmitters || historyLog::enabled() || !expandLandscape)) {
        std::vector<Quad> full(count);
        for(unsigned i=0;i<count;++i) full[i]=landscape::expand(packed[i]);
        return setSection(key,full.data(),count);
    }
    const size_t inputBytes = (packed ? sizeof(landscape::Face) : sizeof(Quad))*count;
    // Vanilla often rebuilds a section without changing it: an identical upload changes nothing
    // (no transfer, no GAS build, no IAS/light-table/reference invalidation).
    const auto old = sections.find(key);
    // Captures retain the quads for CPU tracing. There is no reason to read
    // every byte of a new section twice. On a repeated upload we can compare
    // exactly. Live terrain has no host copy and uses an in-process hash.
    uint64_t revision;
    if (allEmitters) {
        if (old!=sections.end() && old->second.host.size()==count &&
            !std::memcmp(data,old->second.host.data(),inputBytes)) return;
        revision=++buildNumber;
    } else {
        const void* input=packed?static_cast<const void*>(packed):data;
        revision=std::hash<std::string_view>{}({static_cast<const char*>(input),inputBytes});
        if (old!=sections.end() && old->second.count==count && old->second.revision==revision) return;
    }
    Section next;
    next.count=count;
    // Include the entire source mesh, including quads which will shortly
    // become instances. Packed horizon faces only carry vertex colours.
    if (textures.active() && !packed) next.textures=textures.measure(data,count);
    const bool terrain=keyY(key)==key[1];
    static const bool rebind=hostOption::integer("SPECTRALGI_REBIND",1)!=0;
    if(rebind && terrain && !packed && !allEmitters && atlasUvRows>0 && atlasHeight>atlasUvRows+512) {
        next.shapeRevision=terrainRevision::shape(data,count);
        if(old!=sections.end() && old->second.count==count && old->second.shapeRevision==next.shapeRevision) {
            // UV-only detail promotion/retirement. Keep all triangle,
            // cutout, IAS, surface-grid and water buffers at their old
            // addresses. The render stream orders prior consumers before
            // this transfer and publishes the updated footprint next frame.
            auto& same=old->second;
            if(historyLog::enabled()) {
                next.host.assign(data,data+count);
                if(historyLog::watching(lastFlags)) historyLog::section(rendered,key,&same,&next);
                same.host.swap(next.host);
            }
            const size_t bytes=same.regularCount()*sizeof(Quad);
            if(bytes) {
                auto stage=transfer(bytes);
                std::memcpy(stage.data(),data,bytes);
                stage.to(same.quads.get(),0,bytes);
            }
            if(textures.active()) {
                textures.retain(next.textures);
                textures.release(same.textures);
                same.textures=std::move(next.textures);
            }
            same.revision=revision;
            sceneChanged=terrainChanged=true;
            if(nearEye(key,previous,originX,originZ)) recentChange=8;
            return;
        }
    }
    const size_t others=panelCount-(old!=sections.end()?old->second.panels.size():0);
    if (terrain && !packed) instancePanels(next,data,others);
    count=next.regularCount();
    if (count) ensureIndices(count);
    const size_t positionBytes = sizeof(Position)*4*count;
    const size_t quadBytes = sizeof(Quad)*count;
    static const bool splitCutouts=hostOption::integer("SPECTRALGI_CUTOUT_GAS",1)!=0;
    if(preparedBytes && preparedBytes+positionBytes>batchLimit) finishCompaction();
    const auto compact=compactSize(key,next,false);
    const auto pending=deferPositions(positionBytes,compact);
    if(!pending) vertices.reserve(gpu,positionBytes);
    // OptiX needs a single constant stride, while the game's 100-byte quad record
    // appends material after four 24-byte vertices. Use a tightly packed build input.
    unsigned flags = OPTIX_GEOMETRY_FLAG_DISABLE_ANYHIT;
    unsigned emitterFaces = 0;
    if(packed) {
        next.quads.reserve(gpu,quadBytes);
        // A distant face always has material 8. It cannot emit, take
        // part in wet seams, cut a volume or require any-hit. This one
        // stream consumes the short input before it can be overwritten.
        landscapeInput.reserve(gpu,inputBytes);
        auto stage=transfer(inputBytes);
        std::memcpy(stage.data(),packed,inputBytes);
        CUdeviceptr src=landscapeInput.get(),dst=next.quads.get();
        CUdeviceptr pos=pending?pending:vertices.get();
        stage.to(src,0,inputBytes);
        void* args[]={&src,&dst,&pos,&count};
        CU(cuLaunchKernel(expandLandscape,(count+127)/128,1,1,128,1,1,0,gpu.stream,args,nullptr));
    } else if (count) {
        if (terrain) next.water.collect(data,count);
        solidSeams::Builder joints;
        const size_t offsetBytes=splitCutouts?size_t(count)*2:0;
        auto stage = transfer(quadBytes + positionBytes + offsetBytes);
        std::memcpy(stage.data(), data, quadBytes);
        auto* pos = reinterpret_cast<Position*>(stage.data()+quadBytes);
        auto* offsets=stage.data()+quadBytes+positionBytes;
        unsigned cutouts=0;
        for (unsigned q=0; q<count; ++q) {
            const auto& quad = data[q];
            if (terrain) {
                next.surface.add(quad);
                joints.add(quad,q);
            }
            for (const auto& v : quad.v) *pos++ = {v.x,v.y,v.z};
            unsigned material = quad.material & 255u;
            const bool cutout=material==4 || (material==5 && ((quad.material>>16)&1u));
            if (splitCutouts) offsets[2*q]=offsets[2*q+1]=cutout;
            cutouts+=cutout;
            if (material == 3) next.wetBounds.include(quad);
            // Only horizontal sheets can rule out all side proposals.
            // A glass or ice quad can own the common face with water.
            if(material==3 || (quad.v[0].rgba>>24)==3) {
                const float y=quad.v[0].y;
                next.waterSides|=quad.v[1].y!=y || quad.v[2].y!=y || quad.v[3].y!=y;
            }
            if (quad.material==waterMask::record) {
                // Preserve all other primitive IDs and previous corners.
                std::fill_n(pos-4,4,Position{});
                waterMask::Volume box{};
                if(key[1]>=ENTITY_KEY_Y/2 && waterMask::describe(box,quad))
                    next.exclusions.push_back(box);
                continue;
            }
            if (!allEmitters && windowSun::relevant(material) && windowSun::enabled())
                next.panes.emplace_back(quad);
            if (material == 5) gatherEmitter(next, key, quad, q, emitterFaces);
            if (material == diffusion::MATERIAL) {
                diffusion::Face patch;
                if (diffusion::describe(quad,q,patch)) next.patches.push_back(patch);
            }
        }
        // A reversed duplicate would make the tint and the sign of
        // mediumAt() depend on traversal order even with displacement off.
        auto* packed=reinterpret_cast<Position*>(stage.data()+quadBytes);
        auto hide=[&](unsigned id) { std::fill_n(packed+4*id,4,Position{}); };
        for (auto id:next.water.twins) hide(id);
        next.seams=joints.finish();
        if(next.seams) {
            matchSeams(key,next);
            next.seams->suppress(hide);
        }
        if (cutouts) flags=OPTIX_GEOMETRY_FLAG_NONE;
        next.mixedCutouts=splitCutouts && cutouts && cutouts<count;
        next.quads.reserve(gpu,quadBytes+(next.mixedCutouts?offsetBytes:0));
        stage.to(next.quads.get(), 0, quadBytes);
        if (next.mixedCutouts) stage.to(next.cutoutOffsets(),quadBytes+positionBytes,offsetBytes);
        stage.to(pending?pending:vertices.get(),quadBytes,positionBytes);
    }
    next.geometryFlags=flags;
    if(count && !pending) next.handle=triangles(count,sizeof(Position),indices.get(),flags,next.gas,Build::Static,compact,next.cutoutOffsets());
    // A changed resident section near the camera (an edit, not vanilla's lazy first build or an
    // identical rebuild) caps the classic history for a few frames so its lighting settles.
    next.revision = revision;
    if (old!=sections.end() && nearEye(key,previous,originX,originZ)) recentChange=8;
    if (allEmitters || historyLog::enabled()) next.host.assign(data, data + next.count);
    if (!allEmitters && historyLog::watching(lastFlags))
        historyLog::section(rendered,key,old==sections.end()?nullptr:&old->second,&next);
    if(!next.panes.empty() || (old!=sections.end() && !old->second.panes.empty())) panesDirty=true;
    if((next.seams && !next.seams->edges.empty()) ||
       (old!=sections.end() && old->second.seams && !old->second.seams->edges.empty())) seamsDirty=true;
    // A geometry-only replacement can keep the light cut. If insertion
    // or removal renumbers a different section, rebuildScene checks its
    // new instance id before either renderer can sample the table.
    if (!next.lights.empty() || (old!=sections.end() && !old->second.lights.empty())) lightsDirty=true;
    const auto total=others+next.panels.size();
    if (textures.active()) {
        textures.retain(next.textures);
        if (old!=sections.end()) textures.release(old->second.textures);
    }
    sections.insert_or_assign(key, std::move(next));
    panelCount=unsigned(total);
    invalidate(key);
}

// Where the corners of a traced entity section's quads were one frame ago (section-local, 12 floats per quad in the
// order of the quads just uploaded): the motion of entity pixels (pathtrace.cu previousPoint). Stored relative to
// the floating origin, like the rays.
void Renderer::setSectionPrevious(Key key, const float* positions, unsigned count) {
    const auto found = sections.find(key);
    if (found == sections.end()) return;
    Section& section = found->second;
    section.previousQuads = 0;
    if (!positions || !count || count != section.count) return;
    const size_t floats = size_t(count)*12;
    section.previous.reserve(gpu, floats*sizeof(float));
    auto stage = transfer(floats*sizeof(float));
    const float offset[3] = {float(key[0]*16.0-originX), keyY(key)*16.0f, float(key[2]*16.0-originZ)};
    auto* out = reinterpret_cast<float*>(stage.data());
    for (size_t i=0; i<floats; ++i) out[i] = positions[i]+offset[i%3];
    stage.to(section.previous.get(), 0, floats*sizeof(float));
    section.previousQuads = count;
}

void Renderer::invalidate(Key key) {
    sceneDirty = true;
    sceneChanged = true;
    // (the game's own entities are invisible to primary rays; traced ones change what the camera sees)
    if (keyY(key)==key[1]) {
        surfaceDirty=true;
        if (water.window.covers(key[0],key[1],key[2])) water.dirty=true;
    }
    if (keyY(key)==key[1] || tracedEntities(key) || distantTerrain(key) || key[1]==STRIKE_KEY_Y) terrainChanged=true;
    // Section uploads (edits, and vanilla building sections lazily as they come into view)
    // no longer touch the real-time history: per-pixel depth/normal validation rejects
    // changed geometry, and changed lighting settles within the history cap.
}
void Renderer::remove(Key key) {
    const auto old=sections.find(key);
    if(old==sections.end()) return;
    if(!allEmitters && historyLog::watching(lastFlags)) historyLog::section(rendered,key,&old->second,nullptr);
    if(!old->second.panes.empty()) panesDirty=true;
    if(old->second.seams && !old->second.seams->edges.empty()) seamsDirty=true;
    if (!old->second.lights.empty()) lightsDirty=true;
    panelCount-=unsigned(old->second.panels.size());
    textures.release(old->second.textures);
    sections.erase(old);
    invalidate(key);
}
void Renderer::setOrigin(double x, double z) {
    require(std::isfinite(x) && std::isfinite(z) && std::abs(x)<=1.e8 && std::abs(z)<=1.e8,
            "invalid world origin");
    if (x==originX && z==originZ) return;
    originX=x; originZ=z;
    panesDirty=true;
    water.dirty=true;
    // Every device position changes: transforms, lights, history and the cache's spatial encoding.
    sceneDirty=true; lightsDirty=true; historyValid=false; nrcResetPending=true;
}
void Renderer::reset() {
    edges[0].side=edges[1].side=0;
    edgePending=false;
    lastStandalone=false;
    reconstructionSource=LiveSource::None;
    sections.clear();
    textures.clear();
    panelCache.clear();
    opacityCache.clear();
    panelCount=panelBase=0;
    panelTable.clear();
    seamsDirty=false;
    panesDirty=true;
    if(allEmitters) {
        finishCompaction();
        releaseBuildStorage();
        serialBuilds=false;
    }
    strikeKey={};
    surfaceDirty=true;
    waves={};
    dryVolumes.clear();
    water={};
    spray={};
    // An offline snapshot may have no material maps, even if the previous atlas was the same size.
    // A live reset is only a geometry change: the resource pack can stay loaded across dimensions.
    if (allEmitters) {
        pbrWidth=pbrHeight=atlasUvRows=0;
        materials.reset();
        specAtlas.clear();
        normalAtlas.clear();
        residentMaps=0;
        setHdriNormalized(0,0,nullptr);
        offlineW=offlineH=0;
    }
    restirPrevOk=giPrevOk=false;
    dlss.reset=true;
    nrcResetPending=true;             // a new world: the cache must not reuse the old one's light
    scene=0; emitterCount=0; sceneDirty=true; lightsDirty=true; historyValid=false;
    instances.clear(); sectionTable.clear(); ias.clear(); emitterTable.clear();
    diffusionKey=0; diffusionGraph={}; diffusionFaces.clear(); diffusionSlots.clear();
}
// Reuse the chart while dynamic entities change elsewhere. A change to any
// participating instance ID, transform or surface invalidates the links.
void Renderer::rebuildDiffusion() {
    uint64_t signature=1469598103934665603ull;
    auto mix=[&](uint64_t v) { signature=(signature^v)*1099511628211ull; };
    size_t count=0;
    for (const auto& [key,s]:sections) if (!s.patches.empty()) {
        mix(s.revision); mix(s.instance);
        for (int i:key) mix(uint32_t(i));
        count+=s.patches.size();
    }
    if (!count) { diffusionGraph={}; diffusionKey=0; return; }
    if (signature==diffusionKey && diffusionX==originX && diffusionZ==originZ &&
        diffusionGraph.faces.size()==count) return;
    diffusion::Graph graph;
    graph.faces.reserve(count);
    for (const auto& [key,s]:sections) for (const auto& f:s.patches)
        graph.add(f,s.instance,float(key[0]*16.-originX),float(keyY(key)*16.),float(key[2]*16.-originZ));
    graph.build(&diffusionGraph);
    upload(diffusionFaces,graph.faces.data(),graph.faces.size()*sizeof(diffusion::Face));
    upload(diffusionSlots,graph.slots.data(),graph.slots.size()*sizeof(unsigned));
    diffusionGraph=std::move(graph);
    diffusionKey=signature; diffusionX=originX; diffusionZ=originZ;
}

bool Renderer::matchSeams(const Key& key,Section& section) {
    if(!section.seams) return false;
    return section.seams->refresh([&](int side) -> const solidSeams::Layout* {
        Key adjacent=key;
        adjacent[side/2]+=(side&1)?1:-1;
        auto it=sections.find(adjacent);
        return it==sections.end()?nullptr:it->second.seams.get();
    });
}

void Renderer::refreshSeams() {
    // A neighbour may arrive later in a batch, or leave without an
    // upload of the section that now exposes its face. Rebuild only
    // changed masks after all pending vertex transfers and GAS builds.
    for(auto& [key,section]:sections) {
        if(!matchSeams(key,section)) continue;
        section.gasBuild=0;
        maskedSection(key,section,false);
        if(section.replaceWater) {
            section.dryBuild=0;
            maskedSection(key,section,true);
        }
    }
    finishCompaction();
    seamsDirty=false;
}

void Renderer::collectDryVolumes() {
    dryVolumes.clear();
    for(const auto& [key,section]:sections) for(auto b:section.exclusions) {
        b.center.x+=float(key[0]*16.-originX);
        b.center.y+=keyY(key)*16.f;
        b.center.z+=float(key[2]*16.-originZ);
        b.visibility=tracedEntities(key)?255u:2u;
        dryVolumes.push_back(b);
    }
    if(!dryVolumes.empty()) upload(dryTable,dryVolumes.data(),dryVolumes.size()*sizeof(dryVolumes[0]));
}

void Renderer::rebuildScene() {
    finishCompaction();
    if(seamsDirty) refreshSeams();
    releaseBuildStorage();
    // Animated image updates do not necessarily invalidate the IAS.
    if (textures.changed()) publishTextures();
    if (!sceneDirty) {
        if (waterBoundsDirty) {
            // Preserve the initial count, build flags, handles and output
            // buffer. Any other scene edit (including a compacted GAS)
            // invalidates the fast path before we get here.
            OptixBuildInput input{};
            input.type=OPTIX_BUILD_INPUT_TYPE_INSTANCES;
            input.instanceArray.instances=instances.get();
            input.instanceArray.numInstances=refittableInstances;
            scene=build(input,ias,Build::Refit);
            waterBoundsDirty=false;
        }
        return;
    }
    refittableInstances=0;
    waterBoundsDirty=false;
    for (auto it=panelCache.begin();it!=panelCache.end();)
        if (it->second.expired()) it=panelCache.erase(it); else ++it;
    for (auto it=opacityCache.begin();it!=opacityCache.end();)
        if (it->second.expired()) it=opacityCache.erase(it); else ++it;
    waterSides=false;
    collectDryVolumes();
    if (sections.empty()) { scene=0; diffusionGraph={}; diffusionKey=0; sceneDirty=false; return; }
    std::vector<OptixInstance> inst;
    std::vector<CUdeviceptr> pointers;
    inst.reserve(sections.size()+panelCount+2);
    pointers.reserve(sections.size()+panelCount+2);
    for (auto& [key, section] : sections) {
        waterSides|=section.waterSides;
        OptixInstance i{};
        i.transform[0]=1; i.transform[5]=1; i.transform[10]=1;
        i.transform[3]=float(key[0]*16.0-originX);
        i.transform[7]=keyY(key)*16.0f;
        i.transform[11]=float(key[2]*16.0-originZ);
        i.instanceId = static_cast<unsigned>(pointers.size());
        if (!section.lights.empty() && section.instance!=i.instanceId) lightsDirty=true;
        section.instance = i.instanceId;
        // entity sections: secondary rays only (scene.cuh VIS_SECONDARY; offline rays use mask 255), unless traced
        i.visibilityMask=!distantTerrain(key) && key[1]!=STRIKE_KEY_Y && keyY(key)!=key[1] && !tracedEntities(key) ? 2u : 255u;
        // Keep the fast opaque GAS in regions without water exclusions.
        // Only the instance descriptor changes as a boat crosses a section.
        if(!dryVolumes.empty() && section.wetBounds.lo[0]<=section.wetBounds.hi[0]) {
            for(const auto& box:dryVolumes)
                if(section.wetBounds.overlaps(box,i.transform[3],i.transform[7],i.transform[11])) {
                    i.flags=OPTIX_INSTANCE_FLAG_ENFORCE_ANYHIT;
                    break;
                }
        }
        i.traversableHandle=section.replaceWater?section.dryHandle:section.handle;
        if (i.traversableHandle) inst.push_back(i);
        pointers.push_back(section.quads.get());
    }
    if (water.count) {
        OptixInstance i{};
        i.transform[0]=1; i.transform[5]=1; i.transform[10]=1;
        i.transform[3]=float(water.window.x-originX);
        i.transform[11]=float(water.window.z-originZ);
        i.instanceId=unsigned(pointers.size());
        i.visibilityMask=255u;
        if(!dryVolumes.empty()) i.flags=OPTIX_INSTANCE_FLAG_ENFORCE_ANYHIT;
        i.traversableHandle=water.handle;
        inst.push_back(i);
        pointers.push_back(water.faces.get());
    }
    if (spray.handle) {
        OptixInstance i{};
        i.transform[0]=1; i.transform[5]=1; i.transform[10]=1;
        i.instanceId=unsigned(pointers.size());
        i.visibilityMask=255u;
        i.traversableHandle=spray.handle;
        inst.push_back(i);
        pointers.push_back(spray.faces.get());
    }
    // Append after ordinary sections, water and spray. Existing light hashes,
    // motion lookups and material graphs keep all their original section ids.
    panelBase=unsigned(pointers.size());
    if (panelCount) {
        require(size_t(panelBase)+panelCount<=1u<<24,"too many geometry instances");
        std::vector<PanelPlacement> placements;
        placements.reserve(panelCount);
        for (const auto& [key,section]:sections) for (const auto& item:section.panels) {
            const auto& c=item.copy;
            OptixInstance i{};
            i.transform[0]=i.transform[5]=i.transform[10]=1;
            i.transform[3]=float(key[0]*16.+c.offset[0]-originX);
            i.transform[7]=float(keyY(key)*16+c.offset[1]);
            i.transform[11]=float(key[2]*16.+c.offset[2]-originZ);
            i.instanceId=unsigned(pointers.size());
            i.visibilityMask=255u;
            i.traversableHandle=item.asset->handle;
            if (item.asset->opacityDisabled) i.flags|=OPTIX_INSTANCE_FLAG_DISABLE_OPACITY_MICROMAPS;
            inst.push_back(i);
            pointers.push_back(item.asset->quads.get());
            placements.push_back({section.instance,c.first,c.tint,c.flat});
        }
        require(placements.size()==panelCount,"inconsistent panel instance table");
        upload(panelTable,placements.data(),placements.size()*sizeof(PanelPlacement));
    } else panelTable.clear();
    rebuildDiffusion();
    upload(instances, inst.data(), inst.size()*sizeof(OptixInstance));
    upload(sectionTable, pointers.data(), pointers.size()*sizeof(CUdeviceptr));
    OptixBuildInput input{};
    input.type=OPTIX_BUILD_INPUT_TYPE_INSTANCES;
    input.instanceArray.instances=instances.get();
    input.instanceArray.numInstances=static_cast<unsigned>(inst.size());
    static const bool refit=hostOption::integer("SPECTRALGI_WATER_IAS",1)!=0;
    // The first frame, a frozen reference and every offline shot keep a
    // static IAS. Promote it only on an actual wave or camera change.
    if(refit && water.moving && water.count && !allEmitters)
        refittableInstances=input.instanceArray.numInstances;
    scene=build(input,ias,refittableInstances?Build::Dynamic:Build::Static);
    static const bool report=std::getenv("SPECTRALGI_GAS_LOG")!=nullptr;
    if(report) {
        size_t bytes=0,quads=0,shared=0,opacity=0;
        for(const auto& [key,s]:sections) {
            bytes+=s.gas.size()+s.dryGas.size();
            quads+=s.quads.size();
            shared+=s.count-s.regularCount();
        }
        for (const auto& [hash,weak]:panelCache) if (auto model=weak.lock()) {
            bytes+=model->gas.size();
            quads+=model->quads.size();
        }
        for (const auto& [hash,weak]:opacityCache)
            if (auto masks=weak.lock()) opacity+=masks->array.size();
        std::fprintf(stderr,"[SpectralGI] Panels instances=%u faces=%zu models=%zu descriptors=%zu ias=%zu opacity=%zu\n",
                     panelCount,shared,panelCache.size(),instances.size()+sectionTable.size()+panelTable.size(),ias.size(),opacity);
        std::fprintf(stderr,"[SpectralGI] Geometry sections=%zu quads=%zu gas=%zu compacted=%zu skipped=%zu stale=%zu saved=%zu\n",
                     sections.size(),quads,bytes,compactedCount,compactSkipped,compactStale,compactSavings);
    }
    sceneDirty=false;
}

} // namespace sgi
