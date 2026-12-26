// DLSS Ray Reconstruction bridge. Built with MSVC (links NVIDIA's static NGX loader nvsdk_ngx_s.lib, which
// MinGW cannot link) and loaded at run time by the MinGW-built renderer DLL through this plain C API.
// Every resource is a CUDA texture object over a CUDA array, as the NGX CUDA interface expects.
#include <cuda.h>
#include "ngx_inputs.h"
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <new>
#include "nvsdk_ngx_helpers_dlssd_cuda.h"
#ifndef _WIN32
#define __declspec(x) __attribute__((visibility("default")))      // Linux build (rented GPUs): plain exports
#endif

// The game and the cinema worker own independent CUDA streams. Share
// the SDK lifetime only. All NGX calls pass through this lock, even
// when the two renderers are entered from different Java threads.
struct NgxbSession {
    NVSDK_NGX_Parameter* params{};
    NVSDK_NGX_Handle* feature{};
    CUcontext context{};
    CUstream stream{};
    char message[512]{};

    bool ok(NVSDK_NGX_Result result,const char* operation) {
        if(NVSDK_NGX_SUCCEED(result)) return true;
        std::snprintf(message,sizeof(message),"%s failed: 0x%08x",operation,unsigned(result));
        return false;
    }
};

namespace {
std::mutex apiMutex;
unsigned users{};
CUcontext primary{};

void releaseFeature(NgxbSession& s) {
    if(s.feature) NVSDK_NGX_CUDA_ReleaseFeature(s.feature);
    s.feature=nullptr;
}

void detach(NgxbSession& s) {
    releaseFeature(s);
    if(s.params) NVSDK_NGX_CUDA_DestroyParameters(s.params);
    s.params=nullptr;
    if(--users==0) {
        NVSDK_NGX_CUDA_Shutdown();
        primary=nullptr;
    }
}

bool attach(NgxbSession& s,const wchar_t* featurePath,const wchar_t* dataPath) {
    if(cuCtxSetCurrent(s.context)!=CUDA_SUCCESS) {
        std::snprintf(s.message,sizeof(s.message),"cuCtxSetCurrent failed");
        return false;
    }
    if(users && primary!=s.context) {
        std::snprintf(s.message,sizeof(s.message),"NGX is in use on another CUDA context");
        return false;
    }
    if(!users) {
        const wchar_t* paths[1] = {featurePath};
        NVSDK_NGX_FeatureCommonInfo info{};
        info.PathListInfo.Path = paths;
        info.PathListInfo.Length = 1;
        if (!s.ok(NVSDK_NGX_CUDA_Init_with_ProjectID("3f5d2c1a-8b7e-4a69-9c2d-5e1f0a7b6c43", NVSDK_NGX_ENGINE_TYPE_CUSTOM, "1.0",
                                                   dataPath, &info), "NGX CUDA init")) return false;
        primary=s.context;
    }
    ++users;
    return true;
}

bool available(NgxbSession& s) {
    if (!s.ok(NVSDK_NGX_CUDA_GetCapabilityParameters(&s.params), "NGX capability query")) return false;
    int supported = 0, needsDriver = 0;
    NVSDK_NGX_Parameter_GetI(s.params, NVSDK_NGX_Parameter_SuperSamplingDenoising_Available, &supported);
    NVSDK_NGX_Parameter_GetI(s.params, NVSDK_NGX_Parameter_SuperSamplingDenoising_NeedsUpdatedDriver, &needsDriver);
    if (!supported) {
        int init = 0;
        NVSDK_NGX_Parameter_GetI(s.params, NVSDK_NGX_Parameter_SuperSamplingDenoising_FeatureInitResult, &init);
        std::snprintf(s.message, sizeof(s.message), "DLSS Ray Reconstruction unavailable (needs driver update: %d, init result 0x%08x)",
                      needsDriver, unsigned(init));
        return false;
    }
    std::snprintf(s.message, sizeof(s.message), "DLSS Ray Reconstruction available");
    return true;
}

NgxbSession* openSession(void* context,void* stream,const wchar_t* folder,const wchar_t* logs,char* error,unsigned capacity) {
    std::lock_guard<std::mutex> guard(apiMutex);
    auto* s=new(std::nothrow) NgxbSession;
    if(s) {
        s->context=static_cast<CUcontext>(context);
        s->stream=static_cast<CUstream>(stream);
        if(attach(*s,folder,logs)) {
            if(available(*s)) return s;
            detach(*s);
        }
    }
    std::snprintf(error,capacity,"%s",s?s->message:"Could not allocate NGX session");
    delete s;
    return nullptr;
}

void closeSession(NgxbSession* s) {
    if(!s) return;
    std::lock_guard<std::mutex> guard(apiMutex);
    detach(*s);
    delete s;
}

const char* message(const NgxbSession* s) { return s->message; }

int optimal(NgxbSession* s,unsigned w,unsigned h,int quality,unsigned* width,unsigned* height,
            unsigned* minW,unsigned* minH,unsigned* maxW,unsigned* maxH) {
    std::lock_guard<std::mutex> guard(apiMutex);
    float sharpness=0;
    return s->ok(NGX_DLSSD_GET_OPTIMAL_SETTINGS(s->params,w,h,NVSDK_NGX_PerfQuality_Value(quality),
                 width,height,maxW,maxH,minW,minH,&sharpness),"DLSS optimal settings")?1:0;
}

void release(NgxbSession* s) {
    std::lock_guard<std::mutex> guard(apiMutex);
    releaseFeature(*s);
}

int create(NgxbSession* s,unsigned width,unsigned height,unsigned outWidth,unsigned outHeight,int quality) {
    std::lock_guard<std::mutex> guard(apiMutex);
    releaseFeature(*s);
    NVSDK_NGX_CUDA_DLSSD_Create_Params create{};
    create.InCUContext = s->context;
    create.InCUStream = s->stream;
    create.Feature.InWidth = width;
    create.Feature.InHeight = height;
    create.Feature.InTargetWidth = outWidth;
    create.Feature.InTargetHeight = outHeight;
    create.Feature.InPerfQualityValue = NVSDK_NGX_PerfQuality_Value(quality);
    // Linear HDR radiance, render-resolution motion vectors in pixels, linear view depth.
    // Alpha (coverage over the vanilla frame) is upscaled with the colour so the two never disagree.
    create.Feature.InFeatureCreateFlags = NVSDK_NGX_DLSS_Feature_Flags_IsHDR | NVSDK_NGX_DLSS_Feature_Flags_MVLowRes |
                                          NVSDK_NGX_DLSS_Feature_Flags_AlphaUpscaling;
    if (const char* e = std::getenv("SPECTRALGI_RR_AUTOEXP"); e && e[0] == '1')       // tests
        create.Feature.InFeatureCreateFlags |= NVSDK_NGX_DLSS_Feature_Flags_AutoExposure;
    // Roughness travels in the normals texture's alpha channel.
    create.Feature.InRoughnessMode = NVSDK_NGX_DLSS_Roughness_Mode_Packed;
    create.Feature.InUseHWDepth = NVSDK_NGX_DLSS_Depth_Type_Linear;
    // DLSS 4.5 Ray Reconstruction (SDK 310.9.x): preset F = "RR2", the second-generation transformer model, for
    // every quality mode. Set explicitly: the "default" preset may change with a driver OTA.
    const char* presets[6] = {NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_DLAA,
                              NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Quality,
                              NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Balanced,
                              NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Performance,
                              NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraPerformance,
                              NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraQuality};
    // SPECTRALGI_RR_PRESET (tests): D, E or F
    unsigned preset = NVSDK_NGX_RayReconstruction_Hint_Render_Preset_F;
    if (const char* e = std::getenv("SPECTRALGI_RR_PRESET")) {
        if (e[0] == 'D' || e[0] == 'd') preset = NVSDK_NGX_RayReconstruction_Hint_Render_Preset_D;
        else if (e[0] == 'E' || e[0] == 'e') preset = NVSDK_NGX_RayReconstruction_Hint_Render_Preset_E;
    }
    for (const char* p : presets) NVSDK_NGX_Parameter_SetUI(s->params, p, preset);
    return s->ok(NGX_CUDA_CREATE_DLSSD_EXT(&s->feature, s->params, &create), "DLSS-RR create") ? 1 : 0;
}

int evaluate(NgxbSession* s,const NgxbInputs* in) {
    std::lock_guard<std::mutex> guard(apiMutex);
    if (!s->feature) { std::snprintf(s->message, sizeof(s->message), "DLSS-RR feature not created"); return 0; }
    CUtexObject color = in->color, output = in->output, depth = in->depth, motion = in->motion;
    CUtexObject diffuse = in->diffuseAlbedo, specular = in->specularAlbedo, normals = in->normals, roughness = in->roughness;
    NVSDK_NGX_CUDA_DLSSD_Eval_Params eval{};
    eval.pInColor = &color;
    eval.pInOutput = &output;
    eval.pInDepth = &depth;
    eval.pInMotionVectors = &motion;
    eval.pInDiffuseAlbedo = &diffuse;
    eval.pInSpecularAlbedo = &specular;
    eval.pInNormals = &normals;
    eval.pInRoughness = &roughness;
    eval.InJitterOffsetX = in->jitterX;
    eval.InJitterOffsetY = in->jitterY;
    eval.InReset = in->reset;
    eval.InMVScaleX = 1.0f;
    eval.InMVScaleY = 1.0f;
    eval.InRenderSubrectDimensions.Width = in->renderWidth;
    eval.InRenderSubrectDimensions.Height = in->renderHeight;
    eval.pInWorldToViewMatrix = const_cast<float*>(in->worldToView);
    eval.pInViewToClipMatrix = const_cast<float*>(in->viewToClip);
    eval.InFrameTimeDeltaInMsec = in->frameMs;
    eval.InPreExposure = in->preExposure;
    return s->ok(NGX_CUDA_EVALUATE_DLSSD_EXT(s->feature, s->params, &eval), "DLSS-RR evaluate") ? 1 : 0;
}

} // namespace

extern "C" __declspec(dllexport) int ngxb_query(unsigned revision,unsigned bytes,NgxbApi* api) {
    if(!api || revision!=NgxbApi::Revision || bytes!=sizeof(NgxbApi)) return 0;
    *api={openSession,closeSession,message,optimal,create,evaluate,release};
    return 1;
}
