// The top-level scene contains one optional dynamic water mesh. The
// section quads and their primitive numbers stay immutable for lighting,
// material lookups, snapshots, edits and restoration of the full terrain.
#include "renderer.h"
#include "water_height.cuh"
#include "sea/breakers.cuh"
#include "impact_spray.h"

namespace sgi {

// Rebuild an existing section after a border edit, or lazily create
// the dry variant for water displacement. Collapse faces in the index
// buffer so lighting, material and subsurface ids remain unchanged.
void Renderer::maskedSection(const Key& key,Section& section,bool dry) {
    const unsigned count=section.regularCount();
    if (!count || (dry && section.water.original.size()==count)) return;
    const size_t row=4*sizeof(Vertex);
    vertices.reserve(gpu,row*count);
    CUDA_MEMCPY2D copy{};
    copy.srcMemoryType=copy.dstMemoryType=CU_MEMORYTYPE_DEVICE;
    copy.srcDevice=section.quads.get();
    copy.srcPitch=sizeof(Quad);
    copy.dstDevice=vertices.get();
    copy.dstPitch=copy.WidthInBytes=row;
    copy.Height=count;
    CU(cuMemcpy2DAsync(&copy,gpu.stream));
    const size_t bytes=size_t(count)*6*sizeof(unsigned);
    water.dryIndices.reserve(gpu,bytes);
    auto staging=transfer(bytes);
    unsigned* out=reinterpret_cast<unsigned*>(staging.data());
    for (unsigned i=0;i<count;++i) {
        const unsigned a=i*4;
        const unsigned face[6]={a,a+1,a+2,a,a+2,a+3};
        std::memcpy(out+6*i,face,sizeof(face));
    }
    auto hide=[&](unsigned id){ std::fill_n(out+6*id,6,4*id); };
    if(dry) for (unsigned id:section.water.original) hide(id);
    for (unsigned id:section.water.twins) hide(id);
    if(section.seams) section.seams->suppress(hide);
    staging.to(water.dryIndices.get(),0,bytes);
    auto& handle=dry?section.dryHandle:section.handle;
    handle=triangles(count,sizeof(Vertex),water.dryIndices.get(),section.geometryFlags,
                     dry?section.dryGas:section.gas,Build::Static,compactSize(key,section,dry),section.cutoutOffsets());
}

// Keep airborne parcels in a separate GAS after all persistent instances.
// A splash neither renumbers terrain hits nor invalidates the light tree,
// subsurface charts, block atlas or temporal history of the whole scene.
void Renderer::prepareSpray(const CameraBlock& camera) {
    const bool falls=waves.falls.offset!=nullptr;
    const bool local=waves.impulses && (waves.hullStamp || waves.wakes);
    const bool active=(falls || local) && (unsigned(camera[C_FEATURES])&WATER_SPRAY);
    if(!active) {
        if(!spray.dirty || spray.handle) {
            if(spray.handle) sceneDirty=true;
            spray={};
        }
        return;
    }
    const float wind=.018f*std::clamp(camera[C_SPEED],0.f,28.f);
    const V breeze=vec(wind*std::cos(camera[C_WIND]),0.f,wind*std::sin(camera[C_WIND]));
    const float shutter=particleTime.shutter(camera.data());
    const V eye=allEmitters?gray(0.f):read3(camera.data());
    SurfaceGrid grid=waves.surface;
    grid.columns=surfaceAtlas.data.data();
    const std::array<float,9> state{eye.x,eye.y,eye.z,grid.x,grid.z,waves.clock,shutter,breeze.x,breeze.z};
    if(!spray.dirty && state==spray.previous && falls==spray.falls && local==spray.local &&
       waves.hullStamp==spray.hullStamp && !std::memcmp(spray.impacts,waves.wake,sizeof(waves.wake))) return;
    auto& mesh=spray.parcels;
    const weather::spray::Controls controls{eye,breeze,waves.clock,shutter,allEmitters};
    if(falls) weather::spray::generate(mesh,surfaceAtlas,grid,controls);
    else mesh.clear();
    if(local) weather::spray::local(mesh,rippleField,waves,controls);
    const unsigned count=unsigned(mesh.size());
    if(!mesh.empty()) {
        const size_t quads=sizeof(Quad)*count,positions=sizeof(Position)*4*count;
        ensureIndices(count);
        spray.faces.reserve(gpu,quads);
        vertices.reserve(gpu,positions);
        auto staged=transfer(quads+positions);
        std::memcpy(staged.data(),mesh.data(),quads);
        auto* pos=reinterpret_cast<Position*>(staged.data()+quads);
        for(const Quad& q:mesh) for(const auto& v:q.v) *pos++={v.x,v.y,v.z};
        staged.to(spray.faces.get(),0,quads);
        staged.to(vertices.get(),quads,positions);
        spray.handle=triangles(count,sizeof(Position),indices.get(),OPTIX_GEOMETRY_FLAG_DISABLE_ANYHIT,spray.gas);
        sceneDirty=true;
    } else if(spray.handle) {
        spray.handle=0;
        sceneDirty=true;
    }
    spray.previous=state;
    spray.local=local;
    spray.falls=falls;
    spray.hullStamp=waves.hullStamp;
    std::memcpy(spray.impacts,waves.wake,sizeof(waves.wake));
    spray.dirty=false;
}

// Generate one coherent sea per renderer and clock value. The transform
// never depends on the camera or the floating origin. All passes, including
// light paths, query the same spline and see identical wave phases.
void Renderer::prepareSea(const CameraBlock& camera) {
    const int flags=int(camera[C_FEATURES]);
    if(!(flags&WATER_SPECTRUM) || !waves.count || camera[C_SWELL]<=0.f || atmosphereCache.code.empty()) return;
    initEnvironmentKernels();
    auto& c=ocean;
    if(!c.reduce) {
        CUmodule module=atmosphereCache.module;
        CU(cuModuleGetFunction(&c.modes,module,"seaModes"));
        CU(cuModuleGetFunction(&c.rows,module,"seaRows"));
        CU(cuModuleGetFunction(&c.cols,module,"seaColumns"));
        CU(cuModuleGetFunction(&c.slopes,module,"seaSlopes"));
        CU(cuModuleGetFunction(&c.breakRows,module,"seaBreakRows"));
        CU(cuModuleGetFunction(&c.breakCols,module,"seaBreakColumns"));
        CU(cuModuleGetFunction(&c.reduce,module,"seaReduce"));
    }
    const float speed=std::clamp(camera[C_SPEED],0.f,28.f);
    sea::Wind input{speed,std::cos(camera[C_WIND]),std::sin(camera[C_WIND]),camera[C_SWELL],
                    (flags&WATER_GEOMETRY)?(flags&WATER_GEOMETRY_FINE?16:8):0};
    const int layers=input.rate?sea::LAYERS:sea::BANDS;
    const bool filter=!allEmitters;
    const bool foam=camera[C_WHITECAPS]>0.f && speed>3.87f;
    const bool updated=!c.valid || std::memcmp(&input,&c.wind,sizeof(input))!=0;
    const double time=particleTime.clock(camera.data());
    const bool evolve=updated || c.time!=time;
    if(evolve) c.historyValid=false;
    if(evolve || (filter && !c.moments.size()) || (foam && !c.historyValid)) {
        c.valid=false;
        c.spectrum.reserve(gpu,sea::LAYERS*sea::CELLS*sizeof(F4));
        c.work.reserve(gpu,sea::LAYERS*sea::CELLS*sizeof(F4));
        c.controls.reserve(gpu,sea::LAYERS*sea::PADDED*sizeof(float));
        if(filter) c.moments.reserve(gpu,sea::BANDS*sea::MIPS*sizeof(F4));
        if(foam) c.history.reserve(gpu,sea::BANDS*sea::CELLS*sizeof(F4));
        sea::Transform transform{c.spectrum.as<F4>(),c.work.as<F4>(),c.controls.as<float>(),c.moments.as<F4>(),
                                 input,time,c.history.as<F4>()};
        int level=0;
        void* args[]={&transform,&level};
        auto launchKernel=[&](CUfunction fn,int count,int threads) {
            CU(cuLaunchKernel(fn,count,1,1,threads,1,1,0,gpu.stream,args,nullptr));
        };
        if(updated) launchKernel(c.modes,layers*sea::CELLS/128,128);
        if(evolve) {
            launchKernel(c.rows,layers*sea::N,sea::N/2);
            launchKernel(c.cols,layers*sea::N,sea::N/2);
        }
        if(foam && !c.historyValid) {
            launchKernel(c.breakRows,sea::BANDS*sea::N,sea::N/2);
            launchKernel(c.breakCols,sea::BANDS*sea::N,sea::N/2);
            c.historyValid=true;
        }
        if(filter) {
            launchKernel(c.slopes,sea::BANDS*sea::CELLS/128,128);
            for(level=1;level<=sea::LOG;++level)
                launchKernel(c.reduce,((sea::BANDS*sea::CELLS>>(2*level))+127)/128,128);
        }
        c.wind=input;
        c.time=transform.time;
        c.valid=true;
    }
    // Only the guide's proposal width depends on this fit. Optical paths
    // and their densities use the actual surface derivatives.
    const float curvature=.59f*input.scale*std::clamp(.56f-.044f*speed,.24f,.53f)*smooth01(speed*.4f);
    const auto drift=windDisplacement(camera.data(),particleTime.residual);
    const auto crests=sea::breakers(foam?c.history.as<F4>():nullptr,input,camera[C_WHITECAPS],drift.x,drift.z);
    waves.ocean={c.controls.as<float>(),filter?c.moments.as<F4>():nullptr,curvature,crests};
}

void Renderer::prepareWater(const CameraBlock& camera) {
    prepareSpray(camera);
    const unsigned features=unsigned(camera[C_FEATURES]);
    const bool enabled=(features&WATER_GEOMETRY) && waves.count &&
                       (camera[C_SWELL]>0.f || waves.impulses || waves.falls.offset);
    if (!enabled && !water.count) return;
    const auto window=waterMesh::Window::around(originX+camera[0],camera[1],originZ+camera[2],
                                               enabled?((features&WATER_GEOMETRY_FINE)?2:1):0);
    const bool needMap=allEmitters || spectralActive;
    const bool rebuild=water.dirty || !(water.window==window) ||
                       (water.count && needMap && water.lookup.empty());
    if (rebuild) {
        waterMesh::Layout next(window);
        if (enabled) for (auto& [key,section]:sections) {
            if (!section.water.cells.empty() && window.covers(key[0],key[1],key[2]))
                next.append(section.water,key[0],key[1],key[2]);
        }
        next.finish();
        if (next.fine || water.count) {
            sceneDirty=true;
            for (auto& [key,section]:sections) {
                section.replaceWater=next.fine && !section.water.cells.empty() && window.covers(key[0],key[1],key[2]);
                if (section.replaceWater) {
                    if(!section.dryHandle) maskedSection(key,section,true);
                } else if (section.dryHandle) {
                    section.dryGas.clear();
                    section.dryHandle=0;
                    section.dryBuild=0;
                }
            }
        }
        if (next.fine) {
            upload(water.cells,next.cells.data(),sizeof(WaterPatch)*next.cells.size());
            water.heights.reserve(gpu,sizeof(float)*next.samples());
            water.faces.reserve(gpu,sizeof(Quad)*next.quads());
            ensureIndices(next.quads());
            if (needMap) {
                water.lookup=next.lookup();
                upload(water.columns,water.lookup.data(),water.lookup.size()*sizeof(WaterTop));
            } else water.lookup.clear();
            water.count=next.quads();
            water.fine=next.fine;
            water.atEye.clear();
            for (unsigned i=0;i<next.fine;++i) {
                const auto& c=next.cells[i];
                if (std::abs(c.x+.5f)<=2.5f && std::abs(c.z+.5f)<=2.5f && std::abs(c.y-window.y)<2.125f)
                    water.atEye.push_back(c);
            }
        } else {
            water=WaterState{};
        }
        static const bool diagnostics=std::getenv("SPECTRALGI_WATER_LOG")!=nullptr;
        if (diagnostics) std::fprintf(stderr,
            "[SpectralGI] water quality %d at %d,%d,%d: %zu patches, %u refined, %u quads\n",
            window.quality,window.x,window.y,window.z,next.cells.size(),water.fine,water.count);
        water.window=window;
        water.dirty=false;
    }
    water.moving=false;
    if (!water.count) return;
    // Frozen snapshots, converging references and paused frames share
    // the same acceleration structure. All writes share the render stream.
    if (!rebuild && std::memcmp(water.eye,camera.data(),sizeof(water.eye))==0 &&
        std::memcmp(&water.previous,&waves,sizeof(waves))==0) return;
    // A refit preserves patch order and the two triangle ids. Ping-pong
    // the height grid for reprojection, not the full transient quad buffer.
    if (!allEmitters && !rebuild) {
        water.history.reserve(gpu,water.heights.size());
        std::swap(water.history,water.heights);
        water.moving=true;
    }
    vertices.reserve(gpu,4*sizeof(Position)*water.count);
    Params p{};
    auto& b=p.waterMesh;
    b.cells=water.cells.as<WaterPatch>();
    b.heights=water.heights.as<float>();
    b.faces=water.faces.as<Quad>();
    b.positions=vertices.as<float>();
    b.fine=water.fine;
    b.rate=window.rate();
    b.radius=window.radius();
    b.offsetX=float(window.x-originX);
    b.offsetZ=float(window.z-originZ);
    p.waves=waves;
    std::copy_n(camera.data(),3,p.camera);
    upload(launchParams,&p,sizeof(p));
    launch(WaterHeight,b.fine*(b.rate+1)*(b.rate+1),1);
    launch(WaterMesh,water.count,1);
    const auto previousHandle=water.handle;
    water.handle=triangles(water.count,sizeof(Position),indices.get(),OPTIX_GEOMETRY_FLAG_DISABLE_ANYHIT,
                           water.gas,rebuild?Build::Dynamic:Build::Refit);
    water.previous=waves;
    std::copy_n(camera.data(),3,water.eye);
    // A wave refit can move the child's bounds without changing any
    // descriptor. This only applies inside one stable water window.
    if (!sceneDirty && water.moving && refittableInstances && scene && previousHandle==water.handle)
        waterBoundsDirty=true;
    else sceneDirty=true;
}

// The Java medium comes from the unmodified game. Override only a water
// or air start inside the wave envelope. Refraction in a separate glass
// or ice volume keeps its explicitly captured medium.
unsigned Renderer::waterAtEye(CameraBlock& camera,unsigned medium) {
    // Both callers have rebuilt the scene at this instant. A probe
    // before prepareWater() would still see the preceding surface.
    if (medium==ProbeCamera) medium=mediumAt(camera[0],camera[1],camera[2]);
    // Legacy captures stored only the underwater bit. Keep the packed
    // material, atmospheric sources, path starts and exported view in sync.
    else if (!medium && camera[C_UNDERWATER]>.5f) medium=3u;
    camera[C_UNDERWATER]=(medium&255u)==3u?1.f:0.f;
    if (medium && (medium&255u)!=3u) return medium;
    const waterMask::View dry{dryVolumes.data(),unsigned(dryVolumes.size())};
    if (dry.excludes(camera[0],camera[1],camera[2],allEmitters?255u:1u)) {
        camera[C_UNDERWATER]=0.f;
        return 0;
    }
    if (!water.count) return medium;
    WaterMeshBuild b{};
    b.rate=water.window.rate();
    b.radius=water.window.radius();
    b.offsetX=float(water.window.x-originX);
    b.offsetZ=float(water.window.z-originZ);
    const V eye=read3(camera.data());
    for (const auto& c:water.atEye) {
        const float x=eye.x-b.offsetX-c.x,z=eye.z-b.offsetZ-c.z;
        if (x<0.f || x>=1.f || z<0.f || z>=1.f || std::abs(c.y-eye.y)>.115f) continue;
        WaveField host=waves;
        if(waves.climate) host.climate=&climateMap;
        std::vector<float> samples;
        if(waves.ocean.height) {
            // Only a camera within a crest of the surface needs a host
            // crossing test. Do not stall ordinary frames for a readback.
            samples.resize(sea::LAYERS*sea::PADDED);
            CU(cuMemcpyDtoHAsync(samples.data(),ocean.controls.get(),samples.size()*sizeof(float),gpu.stream));
            CU(cuStreamSynchronize(gpu.stream));
            host.ocean.height=samples.data();
            host.ocean.slopes=nullptr;
        }
        if (waves.surface.columns) host.surface.columns=surfaceAtlas.data.data();
        if (waves.impulses) host.impulses=rippleField.tiles.data();
        if (waves.falls.offset) host.falls=surfaceAtlas.falls.view();
        b.cells=&c;
        const bool wet=eye.y<waterMesh::levelAt(b,host,eye);
        camera[C_UNDERWATER]=wet?1.f:0.f;
        return wet?c.material:0u;
    }
    return medium;
}

} // namespace sgi
