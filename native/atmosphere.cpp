// Dynamic, scene-linear environment for both renderers. The same bake is downloaded if Embree joins a job.
#include "renderer.h"
#include "pupil.h"
#include "optics.cuh"
#include "cloud_shadow.cuh"
#include <new>
#include "rainfall.h"
#include "mist.cuh"
#include "atmosphere/grid.h"
#include "atmosphere/convection.h"
#include "atmosphere/focus.h"
#include "atmosphere/glow_response.h"
#include "atmosphere/point_sources.h"
#include "atmosphere/lunar_surface.h"

namespace sgi {
namespace {
std::once_flag catalogueOnce;
stellar::Catalog stars;
std::vector<unsigned> galaxy;
lunar::Surface moon;

// The texture object and its array are released with the owning renderer.
// An interrupted upload can retry without leaking the allocation.
void filteredTexture(CUarray& array,CUtexObject& texture,int width,int depth) {
    if (texture) return;
    if (!array) {
        CUDA_ARRAY3D_DESCRIPTOR a{};
        a.Width=a.Height=width; a.Depth=depth;
        a.Format=CU_AD_FORMAT_UNSIGNED_INT8; a.NumChannels=4;
        CU(cuArray3DCreate(&array,&a));
    }
    CUDA_RESOURCE_DESC r{};
    r.resType=CU_RESOURCE_TYPE_ARRAY; r.res.array.hArray=array;
    CUDA_TEXTURE_DESC t{};
    t.addressMode[0]=t.addressMode[1]=t.addressMode[2]=CU_TR_ADDRESS_MODE_WRAP;
    t.flags=CU_TRSF_NORMALIZED_COORDINATES;
    t.filterMode=CU_TR_FILTER_MODE_LINEAR;
    CU(cuTexObjectCreate(&texture,&r,&t,nullptr));
}
void stageTexture(CUarray array,int width,int depth,CUdeviceptr pixels,CUstream stream) {
    CUDA_MEMCPY3D copy{};
    copy.srcMemoryType=CU_MEMORYTYPE_DEVICE; copy.srcDevice=pixels;
    copy.srcPitch=copy.WidthInBytes=4*width; copy.srcHeight=copy.Height=width;
    copy.Depth=depth;
    copy.dstMemoryType=CU_MEMORYTYPE_ARRAY; copy.dstArray=array;
    CU(cuMemcpy3DAsync(&copy,stream));
}
}

// Both fields use the same small, non-OptiX CUDA module. Water must
// also initialize it when the user has disabled the procedural sky.
void Renderer::initEnvironmentKernels() {
    auto& cache=atmosphereCache;
    if (!cache.module) {
        CUmodule module{};
        const std::string text(cache.code);
        CU(cuModuleLoadDataEx(&module,text.c_str(),0,nullptr,nullptr));
        try {
            CU(cuModuleGetFunction(&cache.balance,module,"airBalance"));
            CU(cuModuleGetFunction(&cache.direct,module,"airDirect"));
            CU(cuModuleGetFunction(&cache.phase,module,"airPhase"));
            CU(cuModuleGetFunction(&cache.bounce,module,"airBounce"));
            CU(cuModuleGetFunction(&cache.view,module,"airView"));
            CU(cuModuleGetFunction(&cache.key,module,"airKey"));
            CU(cuModuleGetFunction(&cache.stars,module,"airStars"));
            CU(cuModuleGetFunction(&cache.droplets,module,"airDroplets"));
            cache.module=module;
        } catch (...) { cuModuleUnload(module); throw; }
    }
}

// The CUDA kernels use the renderer's stream. All matrix and path
// scratch storage can be returned to the pool after solving the atmosphere.
// Only its source field and ground irradiance survive between projections.
void Renderer::solveAir(const CameraBlock& c,bool fullQuality) {
    auto& cache=atmosphereCache;
    if (cache.code.empty()) return; // Legacy program archives bake their own sky.
    initEnvironmentKernels();
    auto g=atmosphere::resolution(fullQuality);
    const auto& tables=atmosphere::daylightTables();
    g.groups=fullQuality?atmosphere::PHOTO_GROUPS:atmosphere::LIVE_GROUPS;
    const auto* bands=fullQuality?tables.photo:tables.live;
    g.columns=airColumns.as<F4>();
    g.key=airColumns.as<F4>()+atmosphere::KEY;
    g.view=airColumns.as<F4>()+atmosphere::DIFFUSE;
    const int base=atmosphere::storage(fullQuality);
    if(sky.groundBands) g.ground=airColumns.as<F4>()+base;
    g.eye=std::clamp((c[1]-60.f)*.001f,.001f,60.f);
    const float x=c[C_SUN],y=c[C_SUN+1],z=c[C_SUN+2];
    g.sun=std::clamp(y/std::sqrt(std::max(1.e-22f,x*x+y*y+z*z)),-1.f,1.f);
    g.turbidity=std::clamp(c[C_TURBIDITY],1.f,12.f);
    const int d=g.zeniths*g.azimuths,cells=g.heights*g.suns,count=d*cells;
    const size_t bytes=size_t(count)*sizeof(F4);
    g.deck=std::clamp((sky.shadow.base+(sky.cloud?.72f/sky.shadow.invHeight:0.f)-60.f)*.001f,.001f,60.f);
    g.moon=sky.moon.values && sky.moon.phase!=4?std::max(0.f,c[C_MOON]):0.f;
    const bool changed=g.turbidity!=cache.turbidity || fullQuality!=cache.detailed;
    const bool project=changed || cache.height!=g.eye || cache.solar!=g.sun || cache.moon!=g.moon;
    if (!project && cache.deck==g.deck) return;
    void* args[]={&g};
    CU(cuLaunchKernel(cache.key,1,1,1,512,1,1,0,gpu.stream,args,nullptr));
    cache.deck=g.deck;
    if (!project) return;

    if (changed) {
        cache.turbidity=-1.f;
        // Streaming retains the same quadrature and scattering orders.
        // It trades reuse between moving cameras for a smaller allocation.
        if (cache.detailed!=fullQuality) {
            cache.source.clear();
            cache.irradiance.clear();
        }
        if (!cache.source.size()) {
            size_t available=0,total=0;
            CU(cuMemGetInfo(&available,&total));
            cache.streaming=fullQuality && (available<bytes*(g.groups+3)+(768ull<<20) ||
                std::getenv("SPECTRALGI_STREAM_SKY")!=nullptr);
        }
    }
    cache.solar=-2.f;
    const int slots=cache.streaming?1:g.groups;
    cache.source.reserve(gpu,slots*bytes);
    cache.irradiance.reserve(gpu,slots*g.suns*sizeof(F4));
    Buffer matrix,first,radiance;
    const bool solve=changed || cache.streaming;
    if (solve) {
        matrix.reserve(gpu,size_t(g.heights)*d*d*sizeof(atmosphere::Weight));
        first.reserve(gpu,bytes);
        radiance.reserve(gpu,bytes);
        g.matrix=matrix.as<atmosphere::Weight>();
        g.first=first.as<F4>();
        g.radiance=radiance.as<F4>();
        CU(cuLaunchKernel(cache.balance,g.heights,1,1,d,1,1,0,gpu.stream,args,nullptr));
    }
    for(int i=0;i<g.groups;i++) {
        g.band=bands[i];
        g.group=i;
        const int slot=cache.streaming?0:i;
        g.source=cache.source.as<F4>()+slot*count;
        g.irradiance=cache.irradiance.as<F4>()+slot*g.suns;
        if (solve) {
            CU(cuLaunchKernel(cache.direct,(count+127)/128,1,1,128,1,1,0,gpu.stream,args,nullptr));
            for(int n=1;n<=g.orders;n++) {
                CU(cuLaunchKernel(cache.phase,cells,1,1,d,1,1,0,gpu.stream,args,nullptr));
                if(n<g.orders) CU(cuLaunchKernel(cache.bounce,(count+127)/128,1,1,128,1,1,0,gpu.stream,args,nullptr));
            }
        }
        CU(cuLaunchKernel(cache.view,(g.width+15)/16,(g.height+g.height/2+8)/8,1,16,8,1,0,gpu.stream,args,nullptr));
    }
    cache.turbidity=g.turbidity;
    cache.detailed=fullQuality;
    cache.height=g.eye;
    cache.solar=g.sun;
    cache.moon=g.moon;
}

void installCelestialData(const char* data,size_t bytes,const char* surface,size_t length,
                          const char* light,size_t gridBytes) {
    std::call_once(catalogueOnce,[&] {
        stars=stellar::parse(data,bytes);
        moon.data=lunar::parse(surface,length);
        galaxy=stellar::diffuse(light,gridBytes);
    });
}
void hostCelestialData(SkyDome& sky) {
    if(sky.stars.ranges) {
        sky.stars.ranges=stars.cells.data();
        sky.stars.records=stars.entries.data();
        sky.stars.galaxy=galaxy.data();
    }
    if(sky.moon.values) sky.moon.values=moon.profile(sky.moon.phase);
}
void Renderer::prepareCelestialData(const CameraBlock& c) {
    const unsigned flags=unsigned(c[C_FEATURES]);
    if((flags&LUNAR_PROFILE) && c[C_SUN+1]<=0.f) {
        const int phase=(flags>>MOON_SHIFT)&7;
        const int caps=phase==4?0:MOON_CAPS;
        if(lunarPhase!=phase || !lunarFlux.size()) {
            upload(lunarFlux,moon.profile(phase),sizeof(float)*(lunar::SIZE+4*caps));
            lunarPhase=phase;
        }
        sky.moon=lunar::orient(-unit(read3(c.data()+C_SUN)),phase,lunarFlux.as<float>());
        sky.moon.caps=caps;
    }
    sky.moon.axis.w=c[C_MOON_OM];
    if(!(flags&STELLAR_SKY)) return;
    auto& field=sky.stars;
    field=stellar::orientation(unit(read3(c.data()+C_SUN)),c[C_STARS],sat(c[C_RAIN]));
    if(!(field.intensity>0.f)) return;
    require(!stars.cells.empty() && !stars.entries.empty(),"HYG catalogue has not been installed");
    if(!starCells.size()) upload(starCells,stars.cells.data(),stars.cells.size()*sizeof(unsigned));
    if(!starEntries.size()) upload(starEntries,stars.entries.data(),stars.entries.size()*sizeof(StarEntry));
    if(!starlightGrid.size()) upload(starlightGrid,galaxy.data(),galaxy.size()*sizeof(unsigned));
    field.galaxy=starlightGrid.as<unsigned>();
    field.ranges=starCells.as<unsigned>();
    field.records=starEntries.as<StarEntry>();
    field.baked=(shaders.mask&(1u<<graphics::Sky))!=0;
}

std::vector<float> Renderer::starGuide() {
    // The analytic response assumes a pinhole in air, standard observer,
    // full sky support and the original catalogue spectra. A custom sky
    // is already baked and a detector can be direction dependent.
    const auto& c=offlineCamera;
    const bool log=std::getenv("SPECTRALGI_STAR_LOG")!=nullptr;
    if(log) std::fprintf(stderr,"[SpectralGI] stellar guide sky=%d map=%d stars=%d baked=%d film=%dx%d "
                           "focus=%g medium=%u water=%g fog=%g mist=%u haze=%g shader=%llx\n",
        int(skyValid),int(sky.map!=nullptr),int(sky.stars.ranges!=nullptr),int(sky.stars.baked),offlineW,offlineH,
        offline.lens.invFocus,offline.cameraMedium,c[C_UNDERWATER],offline.fogDensity,waves.mist.count,c[C_HAZE],shaders.mask);
    if(!skyValid || !sky.map || !sky.stars.ranges || sky.stars.baked || !offlineW || !offlineH ||
       offline.lens.invFocus>0.f || offline.cameraMedium || c[C_UNDERWATER]>.5f ||
       (offline.volumes && offline.fogDensity>0.f) || c[C_HAZE]>0.f ||
       (shaders.mask&((1u<<graphics::Sensor)|(1u<<graphics::Illuminant)))) return {};
    auto plate=stellar::project(stars,sky,c.data(),offlineW,offlineH,offline.filterRadius,offline.filmShift);
    if(!plate.rays.empty() && sky.shadow.samples) {
        if(!atmosphereCache.stars) return {};
        Buffer work;
        const size_t bytes=plate.rays.size()*sizeof(F4);
        upload(work,plate.rays.data(),bytes);
        auto* points=work.as<F4>();
        int count=int(plate.rays.size());
        void* args[]={&sky,&points,&count};
        CU(cuLaunchKernel(atmosphereCache.stars,(count+127)/128,1,1,128,1,1,0,gpu.stream,args,nullptr));
        CU(cuStreamSynchronize(gpu.stream));
        CU(cuMemcpyDtoH(plate.rays.data(),work.get(),bytes));
    }
    if(offline.volumes && waves.mist.count) {
        const MistField field{mistNodes.data(),unsigned(mistNodes.size())};
        for(auto& d:plate.rays)
            d.w*=std::exp(-mist::depth(field,read3(c.data()),color3(d),1.e19f));
    }
    plate.attenuate();
    if(log) std::fprintf(stderr,"[SpectralGI] stellar guide %zu projected stars\n",plate.rays.size());
    return std::move(plate.data);
}

// A single floating-point weight per texel is enough for the narrow
// single-scattering peak. RGB sky programs see all orders during the
// bake, so they need no deferred source. Do not allocate for clear air.
void Renderer::prepareDroplets(const CameraBlock& c,bool clouds,bool incident) {
    auto& f=sky.drops;
    const float phase=c[C_DROPLETS];
    if(!clouds || phase==0.f || atmosphereCache.code.empty()) {
        cloudSingle.clear();
        return;
    }
    // A missing angular field keeps the legacy baked solar cap. Only
    // broaden the phase function when the lunar beam is active.
    const float disc=c[C_SUN+1]<=0.f && sky.moon.values && sky.moon.phase!=4 &&
                     c[C_MOON]>0.f ? c[C_MOON_OM] : 0.f;
    if(phase!=cloudProfileKey || disc!=cloudDiscKey || cloudProfile.size()<sizeof(CloudProfile)) {
        cloudProfile.reserve(gpu,sizeof(CloudProfile));
        auto stage=transfer(sizeof(CloudProfile));
        auto* profile=::new (stage.data()) CloudProfile;
        offline::cloudProfile(*profile,phase,disc,cloudKernel);
        stage.to(cloudProfile.get(),0,sizeof(CloudProfile));
        cloudProfileKey=phase;
        cloudDiscKey=disc;
    }
    cloudColour.reserve(gpu,sizeof(F4)*(cloudDrops::angles+1));
    f.table=cloudProfile.as<CloudProfile>();
    f.ice=phase<0.f;
    f.projected=cloudColour.as<F4>();
    if(incident && !(shaders.mask&(1u<<graphics::Sky))) {
        const int half=sky.width*sky.height/2;
        f.first=c[1]>=sky.shadow.base+1.f/sky.shadow.invHeight ? half : 0;
        f.end=c[1]<=sky.shadow.base ? half : 2*half;
        cloudSingle.reserve(gpu,sizeof(float)*(size_t(f.end-f.first)+size_t(sky.patch.width)*sky.patch.height));
        f.amplitude=cloudSingle.as<float>();
    } else cloudSingle.clear();
}

void Renderer::prepareSky(const CameraBlock& c,bool fullQuality,int outputW,int outputH) {
    const bool enabled=hdriWidth==0 && (int(c[C_FEATURES])&SKY_MODEL);
    if (enabled!=(sky.map!=nullptr)) { historyValid=false; envBaked=false; skyValid=false; }
    const CloudDaylight previous=sky.daylight;
    const CloudOptics previousDrops=sky.drops;
    const SkyPatch previousPatch=sky.patch;
    const bool previousParallax=sky.cloudParallax!=nullptr;
    sky={};
    const bool bands=enabled && (shaders.mask&(1u<<graphics::SkyBands));
    if(!bands) { glowField.clear(); glowResident=false; }
    if (!enabled) {
        cloudParallax.clear();
        cloudSingle.clear();
        cloudDaylight.clear();
        return;
    }
    prepareCelestialData(c);
    const bool hasChart=(shaders.mask & (1u<<graphics::Cloud))!=0;
    const bool clouds=(int(c[C_FEATURES])&VOLUME_CLOUDS) && (c[C_COVER]>0.f || c[C_RAIN]>0.f || hasChart);
    if (clouds) {
        filteredTexture(cloudArray,cloudTexture,CLOUD_DIM,CLOUD_DIM);
        if (!volumeReady) {
            Buffer noise;
            noise.reserve(gpu,4ull*CLOUD_DIM*CLOUD_DIM*CLOUD_DIM);
            Params p{};
            p.sky.noise=noise.as<unsigned>();
            upload(launchParams,&p,sizeof(p));
            launch(CloudVolume,CLOUD_DIM,CLOUD_DIM*CLOUD_DIM);
            stageTexture(cloudArray,CLOUD_DIM,CLOUD_DIM,noise.get(),gpu.stream);
            volumeReady=true;
        }
        filteredTexture(chartArray,chartTexture,CLOUD_CHART,0);
        chartPixels.reserve(gpu,4ull*CLOUD_CHART*CLOUD_CHART);
        sky.field=chartPixels.as<unsigned>();
        sky.chart=chartTexture;
        sky.cloud=cloudTexture;
    }
    sky.width=fullQuality?4096:1536;
    sky.height=sky.width/2;
    sky.detailed=fullQuality;
    const char* patch=hostOption::value("SPECTRALGI_SKY_PATCH");
    if((clouds || bands || (shaders.mask&((1u<<graphics::Sky)|(1u<<graphics::Airglow)))) &&
       !(patch && patch[0]=='0'))
        sky.patch=atmosphere::focus(c.data(),outputW,outputH,sky.height,fullQuality);
    const size_t extra=size_t(sky.patch.width)*sky.patch.height;
    const bool patchChanged=std::memcmp(&sky.patch,&previousPatch,sizeof(SkyPatch))!=0;
    // Growing a device buffer can discard the spherical prefix. A change
    // of basis, including a zoom, only affects the extra chart.
    if(extra>size_t(previousPatch.width)*previousPatch.height) skyValid=false;
    const bool ground=(fullQuality || spectralActive) &&
        std::max({c[C_GROUND],c[C_GROUND+1],c[C_GROUND+2]})>0.f;
    sky.groundBands=ground;
    const size_t airBytes=sizeof(F4)*atmosphere::storage(fullQuality,ground);
    if (airColumns.size()!=airBytes) {
        airReady=skyValid=false;
        atmosphereCache.solar=-2.f;
        airColumns.clear();
        airColumns.reserve(gpu,airBytes);
    }
    const size_t pixels=1+STROKE_SAMPLES+size_t(sky.width)*sky.height+extra;
    skyMap.reserve(gpu,pixels*sizeof(F4));
    sky.columns=airColumns.as<F4>();
    sky.map=skyMap.as<F4>();
    if(bands) {
        const auto bytes=sizeof(GlowWeights)*(GLOW_HEADER+size_t(sky.width)*(sky.height/2)+extra);
        if(bytes>glowField.size()) glowResident=false;
        glowField.reserve(gpu,bytes);
        sky.glow=glowField.as<GlowWeights>();
    }
    // The base volume repeats every 1024 blocks. All other noise frequencies are integer multiples.
    const double scale=std::clamp(double(c[C_CLOUD_SCALE]),.1,10.);
    const auto [dx,dz]=windDisplacement(c.data());
    const double x=originX+c[0]-dx,z=originZ+c[2]-dz;
    sky.scale=float(1./(1024.*scale));
    sky.u=float(std::remainder(x/(1024.*scale),1.));
    sky.v=float(std::remainder(z/(1024.*scale),1.));
    // Static cameras share the exact same environment, including across offline tiles.
    // In live mode update the whole sphere together. Never mix rows from different camera positions.
    decltype(skyKey) k{c[C_SUN],c[15],c[16],c[C_DAYLIGHT],c[C_MOON],c[C_RAIN],c[C_THUNDER],
        c[C_FLASH],c[C_TURBIDITY],c[C_STARS],c[C_AURORA],float(clouds),float(fullQuality),c[C_COVER],
        c[C_CLOUD_BASE],c[C_THICKNESS],sky.scale,clouds?sky.u:0.f,clouds?sky.v:0.f,c[1],c[C_TIME]};
    // The calibrated night floor and diffuse cloud fill use the
    // selected model even with both discs dark and star gain zero.
    // Carry it separately: the two signs of zero compare equal.
    k[42]=float(unsigned(c[C_FEATURES])&(STELLAR_SKY|LUNAR_PROFILE));
    k[40]=sky.moon.values?float(1+sky.moon.phase):0.f;
    k[43]=c[C_SUN+1]<=0.f?c[C_MOON_OM]:0.f;
    for(int i=0;i<3;++i) k[24+i]=c[C_GROUND+i];
    k[39]=c[C_HORIZON]>0.f?1.f:0.f;
    const bool strike=c[C_FLASH]>0.f && strikeKey[1]==STRIKE_KEY_Y;
    if(strike) {
        for(int i=0;i<3;i++) k[27+i]=c[C_STRIKE+i]-c[i];
        k[30]=c[C_STRIKE_TOP]; k[31]=c[C_STRIKE_POWER]; k[32]=c[C_STRIKE_SEED];
        // Omit the narrow diffraction peak. The remaining geometric
        // cross section is partitioned between streaks and finer spray.
        const bool resolved=(int(c[C_FEATURES])&PRECIPITATION)!=0;
        const bool snow=c[C_PRECIP]<0.f;
        const float density=resolved?c[C_RAIN_SCALE]:1.f;
        const float strength=resolved?std::abs(c[C_PRECIP]):c[C_RAIN];
        const rainfall::Distribution drops(rainfall::rate(strength,c[C_THUNDER],density));
        const float total=float(drops.areaAbove(0.));
        const float spray=resolved?float(drops.unresolved()):total;
        // Phase width and the clear-air background are artistic. Snow
        // uses a broader lobe and a rain-equivalent optical cross section.
        sky.pulseScatter=.000035f+spray;
        sky.pulseLoss=.000035f+total;
        sky.pulsePhase=snow?.48f:.76f;
        k[33]=sky.pulseScatter; k[34]=sky.pulseLoss; k[35]=sky.pulsePhase; k[36]=c[C_UNDERWATER];
    }
    // Treat the smaller drops as continuous optical area. Larger
    // streaks have a separate, shutter-integrated presentation layer.
    if ((int(c[C_FEATURES])&RAIN_BOWS) && c[C_PRECIP]>0.f && c[C_RAIN_SCALE]>0.f && c[C_SUN+1]>0.f) {
        const float height=(clouds?c[C_CLOUD_BASE]-28.f*c[C_RAIN]:320.f)-c[1];
        if (height>0.f) {
            const double rate=rainfall::rate(c[C_PRECIP],c[C_THUNDER],c[C_RAIN_SCALE]);
            const rainfall::Distribution drops(rate);
            const double total=drops.areaAbove(0.);
            const bool upper=rate>=4.;
            const double lo=upper?4.:.6,hi=upper?24.:4.;
            // The exponential size distribution is parameterized by its slope.
            const double a=rainfall::Distribution(lo).slope,b=rainfall::Distribution(hi).slope;
            const float t=float(std::clamp((drops.slope-a)/(b-a),0.,1.));
            constexpr size_t bytes=sizeof(RainProfile)*RAIN_PROFILES;
            if (rainProfiles.size()<bytes) upload(rainProfiles,offline::rainProfiles(),bytes);
            sky.rain={rainProfiles.as<RainProfile>(),int(upper),t,
                      float(total-drops.areaAbove(rainfall::edges[0])),float(total),height};
            k[37]=float(rate);
            k[38]=height;
        }
    }
    if (clouds && sky.rain.table) {
        skyTransmission.reserve(gpu,sizeof(float)*pixels);
        sky.airTransmission=skyTransmission.as<float>();
    } else skyTransmission.clear();
    const unsigned chartInputs=clouds?program.environmentInputs(graphics::Cloud):0;
    const unsigned skyInputs=chartInputs|program.environmentInputs(graphics::Sky)|program.environmentInputs(graphics::Key)|
        program.environmentInputs(graphics::Airglow)|program.environmentInputs(graphics::SkyBands);
    if (skyInputs&(1u<<graphics::Wetness)) k[21]=c[C_WET];
    if (clouds || (skyInputs&(1u<<graphics::Wind))) { k[22]=c[C_WIND]; k[23]=c[C_SPEED]; }
    // 0 disables correction. Inside the deck, 1 holds the bake, 2 uses
    // a fixed depth and 3 measures it. Mode 4 measures at all heights.
    static const int requestedDrift=hostOption::integer("SPECTRALGI_CLOUD_DRIFT",3);
    const int driftMode=requestedDrift>=0 && requestedDrift<=4?requestedDrift:3;
    const unsigned authored=(1u<<graphics::Sky)|(1u<<graphics::SkyBands)|(1u<<graphics::Airglow);
    const bool drift=clouds && !fullQuality && driftMode && !strike && !(shaders.mask&authored);
    if (!fullQuality) {
        // A small movement or a game tick should not trigger a full bake at the display rate.
        auto bin=[](float v,float n) { return std::round(v*n); };
        for (int i=0;i<3;++i) k[i]=bin(k[i],1024);
        // The sun and moon share a quantisation bin at the horizon.
        // They illuminate opposite directions, with different spectra.
        // Give the positive half of that one bin its own cache key.
        if(k[1]==0.f && c[C_SUN+1]>0.f) k[1]=.5f;
        for (int i=3;i<=6;++i) k[i]=bin(k[i],64);
        // The stellar and lunar projections use distinct key and transfer
        // records. A dim but active Moon cannot reuse the dark-only table.
        if(sky.moon.values && c[C_MOON]>0.f && k[4]==0.f) k[4]=.5f;
        k[37]=k[37]>0.f?1.f+bin(k[37],32):0.f;
        k[38]=bin(k[38],4);
        const float horizontal=drift?3072.f*std::max(1.f,float(scale)):3072.f;
        k[17]=bin(k[17],horizontal); k[18]=bin(k[18],horizontal); k[19]=bin(k[19],4);
        k[20]=(skyInputs&(1u<<graphics::Time))?bin(k[20],24):c[C_AURORA]>0.f?bin(k[20],12):0.f;
    }
    // The shadow integral is translation invariant: wind and camera motion move the
    // lookup, never the density tile. Angle, weather and convection invalidate the bake.
    // Materialize the column program once, outside every ray and shadow step.
    // Camera motion, advection and an unrelated animated sky stage all reuse it.
    auto used=[&](graphics::Op op,int i) { return chartInputs&(1u<<op)?k[i]:0.f; };
    // Thermal lift changes the density, unlike translation of the field.
    // Invalidate the chart, shadow and dome together, including time zero.
    if(clouds && c[C_CONVECTION]!=0.f)
        sky.convection=atmosphere::cloudPhase(c[C_TIME],c[C_THICKNESS],fullQuality);
    const std::array<float,12> chart{sky.convection,k[13],k[5],k[6],used(graphics::Time,20),
        used(graphics::Sun,0),used(graphics::Sun,1),used(graphics::Sun,2),used(graphics::Daylight,3),
        used(graphics::Wetness,21),used(graphics::Wind,22),used(graphics::Wind,23)};
    const bool chartChanged=clouds && (!skyValid || k[11]!=skyKey[11] || chart!=chartKey);
    const auto sampling=cloud::budget(fullQuality,sky.moon,c[C_SUN+1]);
    std::array<float,12> shape{k[0],k[1],k[2],k[5],k[6],k[13],k[15],sky.scale,k[12],k[22],k[23],
                               float(sampling.steps)};
    bool refresh=false;
    if (clouds) {
        const int width=sampling.side,layers=16;
        const size_t bytes=size_t(width)*width*layers*sizeof(float);
        refresh=chartChanged || shape!=shadowKey || cloudTransmission.size()<bytes;
        cloudTransmission.reserve(gpu,bytes);
        const float base=c[C_CLOUD_BASE]-28.f*std::clamp(c[C_RAIN],0.f,1.f);
        const float thickness=std::clamp(c[C_THICKNESS],4.f,512.f)*(1.f+.5f*std::clamp(c[C_THUNDER],0.f,1.f));
        sky.shadow={cloudTransmission.as<float>(),width,layers,base,1.f/thickness,
                    float(std::remainder((originX-dx)/(1024.*scale),1.)),
                    float(std::remainder((originZ-dz)/(1024.*scale),1.)),sky.scale};
    }
    // The spherical prefix alone provides depth for all directions,
    // even with a moving perspective refinement chart.
    const float cameraHeight=(c[1]-sky.shadow.base)*sky.shadow.invHeight;
    const bool interior=cameraHeight>0.f && cameraHeight<1.f;
    const bool parallax=drift && (driftMode==4 || (driftMode==3 && interior));
    if(previousParallax!=parallax) skyValid=false;
    if(parallax) {
        cloudParallax.reserve(gpu,size_t(sky.width)*sky.height*sizeof(float));
        sky.cloudParallax=cloudParallax.as<float>();
    } else cloudParallax.clear();
    // Only one hemisphere can cross a layer wholly above or below the
    // eye. Retain spectral cloud weights on moonlit nights as well.
    const bool incident=c[C_SUN+1]>-.153f || (sky.moon.values && sky.moon.phase!=4 && c[C_MOON]>0.f);
    if (clouds && (fullQuality || spectralActive) && incident &&
        !(shaders.mask&(1u<<graphics::Sky)) && !atmosphereCache.code.empty()) {
        const int half=sky.width*sky.height/2;
        const int first=c[1]>=sky.shadow.base+1.f/sky.shadow.invHeight ? half : 0;
        const int end=c[1]<=sky.shadow.base ? half : 2*half;
        cloudDaylight.reserve(gpu,sizeof(CloudLight)*(size_t(end-first)+extra));
        sky.daylight={cloudDaylight.as<CloudLight>(),first,end};
    } else cloudDaylight.clear();
    prepareDroplets(c,clouds,incident);
    k[41]=sky.drops.table?c[C_DROPLETS]:0.f;
    if(previousDrops.first!=sky.drops.first || previousDrops.end!=sky.drops.end) skyValid=false;
    // A mode switch or crossing the layer boundary may coincide with
    // an otherwise identical quantised cache key.
    if (previous.first!=sky.daylight.first || previous.end!=sky.daylight.end) skyValid=false;
    const bool reuse=skyValid && skyKey==k && !refresh;
    auto bakePatch=[&] {
        if (!sky.patch.width) return;
        Params q{};
        q.width=sky.patch.width; // distinguish a perspective bake from the sphere
        q.sky=sky;
        q.shaders=shaders;
        std::copy(c.begin(),c.end(),q.camera);
        // The patch fades into the sphere at its border. A rotation
        // inside a cache cell must keep both at the same weather origin.
        if(reuse && drift) {
            q.sky.u=skyAnchor[0]; q.camera[1]=skyAnchor[1]; q.sky.v=skyAnchor[2];
        }
        upload(launchParams,&q,sizeof(q));
        launch(WeatherMap,sky.patch.width,sky.patch.height);
    };
    if (reuse) {
        if(patchChanged) {
            bakePatch();
            envBaked=false;
        }
        if(drift) sky.cloudMotion=atmosphere::cloudMotion(sky,c[1],skyAnchor.data(),driftMode);
        return;
    }
    if(bands && !glowResident) {
        const auto view=program.bind(program.words.data(),c.data(),originX,originZ);
        const bool animated=program.environmentInputs(graphics::SkyBands)!=0;
        const auto response=airglow::response(view,animated);
        auto stage=transfer(sizeof(response.colours));
        std::memcpy(stage.data(),response.colours.data(),sizeof(response.colours));
        stage.to(glowField.get(),0,sizeof(response.colours));
        glowResolved=response.resolved;
        glowResident=!animated;
    }
    if (strike) {
        // Cloud space is relative to the eye. Subtract in double so a
        // recording rebased at the world border sees the same light.
        auto points=strikeLight;
        for(auto& q:points) {
            q.x=float((strikeKey[0]*16.-originX)+q.x-c[0]);
            q.y-=c[1];
            q.z=float((strikeKey[2]*16.-originZ)+q.z-c[2]);
        }
        auto stage=transfer(sizeof(points));
        std::memcpy(stage.data(),points.data(),sizeof(points));
        stage.to(skyMap.get()+(1+size_t(sky.width)*sky.height)*sizeof(F4),0,sizeof(points));
    } else {
        // Embree receives the complete trailing record, also on dry frames.
        CU(cuMemsetD8Async(skyMap.get()+(1+size_t(sky.width)*sky.height)*sizeof(F4),0,
                          sizeof(F4)*STROKE_SAMPLES,gpu.stream));
    }
    Params p{};
    p.sky=sky;
    p.shaders=shaders;
    std::copy(c.begin(),c.end(),p.camera);
    upload(launchParams,&p,sizeof(p));
    if (!airReady) {
        launch(AirColumns,AIR_X,AIR_H);
        const auto& data=atmosphere::daylightTables().data;
        auto stage=transfer(sizeof(data));
        std::memcpy(stage.data(),data,sizeof(data));
        stage.to(airColumns.get()+atmosphere::FLUX*sizeof(F4),0,sizeof(data));
        airReady=true;
    }
    solveAir(c,fullQuality);
    if(sky.drops.table) {
        const bool moonlit=sky.moon.values && sky.moon.phase!=4 && c[C_MOON]>0.f;
        const V s=unit(read3(c.data()+C_SUN));
        F4 axis=four(moonlit?-s:s,0.f);
        void* args[]={&sky.drops,&sky.columns,&axis};
        CU(cuLaunchKernel(atmosphereCache.droplets,(cloudDrops::angles+127)/128,1,1,128,1,1,0,gpu.stream,args,nullptr));
    }
    if (chartChanged) {
        launch(CloudField,CLOUD_CHART,CLOUD_CHART);
        stageTexture(chartArray,CLOUD_CHART,1,chartPixels.get(),gpu.stream);
        chartKey=chart;
    }
    if (refresh) {
        launch(CloudTransmission,sky.shadow.width,sky.shadow.width);
        shadowKey=shape;
    }
    launch(WeatherMap,sky.width,sky.height);
    bakePatch();
    skyKey=k;
    skyAnchor={sky.u,c[1],sky.v};
    skyValid=true;
    envBaked=false;
}

// Integrate the wind before reducing the lattice to local coordinates. Cross a section boundary
// without changing particle identities. Precision is independent of distance from the spawn point.
void Renderer::preparePrecipitation(Params& p,int width,int height) {
    const float* c=p.camera;
    if (!(int(c[C_FEATURES])&PRECIPITATION) || c[C_RAIN_SCALE]<=0.f ||
        c[C_UNDERWATER]>.5f || !(c[12]>0.f && c[13]>0.f)) return;
    const bool local=p.waves.climate!=nullptr;
    const float amount=local?c[C_RAIN]:std::abs(c[C_PRECIP]);
    const unsigned phases=local?climateMap.phases:c[C_PRECIP]<0.f?climate::Snow:climate::Rain;
    if(!(amount>0.f) || !phases) return;
    const float base=(int(c[C_FEATURES])&VOLUME_CLOUDS)?c[C_CLOUD_BASE]-28.f*c[C_RAIN]:320.f;
    if (c[1]>base+20.f) return;
    const size_t bytes=size_t(width)*height*sizeof(F4);
    particles.scratch(gpu,bytes);
    CU(cuMemsetD8Async(particles.get(),0,bytes,gpu.stream));
    auto& a=p.rain;
    a.pixels=particles.as<F4>(); a.width=width; a.height=height;
    a.shutter=particleTime.shutter(c);
    auto decompose=[](double value,int& i,float& f,int period=1048576) {
        const double lo=std::floor(value);
        i=int(std::remainder(lo,double(period)));
        if (i<0) i+=period;
        f=float(value-lo);
    };
    const double speed=std::clamp(double(c[C_SPEED]),0.,28.);
    const auto drift=windDisplacement(c,particleTime.residual);
    const double clock=std::fmod(particleTime.clock(c),double(WEATHER_DAY));
    a.sway=weather::phase(clock*weather::periodicRate(1.55));
    static_assert(RAIN_LAYERS==4);
    // Rain and snow have different fall speeds and horizontal drift.
    // Keep the original lattice keys within each population, including
    // a transition from a homogeneous capture to a mixed region.
    a.phases=phases;
    Drift layers[2*RAIN_LAYERS];
    int count=0;
    const rainfall::Distribution drops(rainfall::rate(amount,c[C_THUNDER],c[C_RAIN_SCALE]));
    for(unsigned phase:{climate::Rain,climate::Snow}) {
        if(!(phase&phases)) continue;
        const bool snow=phase==climate::Snow;
        for(int i=0;i<RAIN_LAYERS;++i) {
            auto& g=layers[count++];
            const double k=(snow?.21:.12)+.04*i;
            const double dx=std::cos(double(c[C_WIND]))*k,dz=std::sin(double(c[C_WIND]))*k;
            g.vx=float(dx*speed); g.vz=float(dz*speed);
            const auto band=drops.band(i);
            // Round the fall over one day to a whole number of cells,
            // keeping the vertical speed within 0.006 mm/s of its model.
            g.periodY=int(std::round((snow ? 1.1+.29*i : double(band.speed))*WEATHER_DAY));
            g.vy=-float(double(g.periodY)/WEATHER_DAY);
            g.probability=snow?std::min(1.f,.46f*amount*c[C_RAIN_SCALE]):band.probability;
            g.radius=band.radius;
            g.ceiling=base;
            decompose(originX+c[0]-k*drift.x,g.x,g.dx);
            decompose(c[1]+g.periodY*(clock/WEATHER_DAY),g.y,g.dy,g.periodY);
            decompose(originZ+c[2]-k*drift.z,g.z,g.dz);
        }
    }
    upload(particleLayers,layers,count*sizeof(Drift));
    a.layers=particleLayers.as<Drift>();
}
void Renderer::launchPrecipitation(const Params& p) {
    if (!p.rain.pixels) return;
    const int sets=p.rain.phases==(climate::Rain|climate::Snow)?2:1;
    launch(Precipitate,RAIN_GRID,RAIN_GRID*RAIN_GRID*RAIN_LAYERS*sets);
}

void Renderer::offlineWaterPath(float* out,int w,int h,unsigned char* visible) {
    require(offlineW>0 && offlineH>0 && out && w>0 && h>0,"water guide needs a scene and a target");
    Params p=offlineLaunch(w,h,offlineCamera);
    const size_t bytes=size_t(w)*h*sizeof(float);
    Buffer guide;
    guide.reserve(gpu,bytes+(visible?size_t(w)*h:0));
    p.waterPath=guide.as<float>();
    if(visible) p.primaryClassOffset=unsigned(bytes);
    p.liveMedium=offline.cameraMedium;
    upload(launchParams,&p,sizeof(p));
    launch(WaterPath,w,h);
    CU(cuStreamSynchronize(gpu.stream));
    CU(cuMemcpyDtoH(out,guide.get(),bytes));
    if(visible) CU(cuMemcpyDtoH(visible,guide.get()+bytes,size_t(w)*h));
}

bool Renderer::offlinePrecipitation(float* layer,int w,int h) {
    require(offlineW>0 && offlineH>0 && layer,"offline weather needs a frame and an RGBA buffer");
    Params p=offlineLaunch(w,h,offlineCamera);
    preparePrecipitation(p,w,h);
    if (!p.rain.pixels) return false;
    Buffer exposure;
    const size_t bytes=size_t(w)*h*sizeof(F4);
    auto& a=p.rain;
    // This layer may be the first launch after beginning a still. A
    // camera pass is not required to initialise its spectrum table.
    if(p.shaders.mask&graphics::ParticleSpectra) upload(offlineBlock,&offline,sizeof(offline));
    a.samples=pupil::samples(offline.lens);
    if(a.samples>1) {
        exposure.reserve(gpu,bytes);
        a.exposure=exposure.as<F4>();
        a.invFocus=offline.lens.invFocus;
    }
    for(a.sample=0;a.sample<a.samples;++a.sample) {
        const auto pos=pupil::quadrature(offline.lens,a.sample);
        a.pupilX=pos.x;
        a.pupilY=pos.y;
        if(a.sample) CU(cuMemsetD8Async(particles.get(),0,bytes,gpu.stream));
        upload(launchParams,&p,sizeof(p));
        launchPrecipitation(p);
        launch(RainDevelop,w,h);
    }
    CU(cuStreamSynchronize(gpu.stream));
    CU(cuMemcpyDtoH(layer,a.exposure?exposure.get():particles.get(),bytes));
    return true;
}
} // namespace sgi
