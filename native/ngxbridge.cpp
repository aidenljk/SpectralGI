// DLSS Ray Reconstruction bridge. Built with MSVC (links NVIDIA's static NGX loader nvsdk_ngx_s.lib, which
// MinGW cannot link) and loaded at run time by the MinGW-built renderer DLL through this plain C API.
// Every resource is a CUDA texture object over a CUDA array, as the NGX CUDA interface expects.
#include <cuda.h>
#include <cstdio>
#include <cstdlib>
#include "nvsdk_ngx_helpers_dlssd_cuda.h"
#ifndef _WIN32
#define __declspec(x) __attribute__((visibility("default")))      // Linux build (rented GPUs): plain exports
#endif

namespace {
NVSDK_NGX_Parameter* params = nullptr;
NVSDK_NGX_Handle* feature = nullptr;
CUcontext context = nullptr;
CUstream stream = nullptr;
bool initialized = false;
char message[512] = "";
bool ok(NVSDK_NGX_Result r, const char* what) {
    if (NVSDK_NGX_SUCCEED(r)) return true;
    std::snprintf(message, sizeof(message), "%s failed: 0x%08x", what, unsigned(r));
    return false;
}
}

extern "C" {
struct NgxbInputs {
    unsigned long long color, output, depth, motion, diffuseAlbedo, specularAlbedo, normals, roughness;
    float jitterX, jitterY, frameMs, preExposure;
    int reset;
    unsigned renderWidth, renderHeight;
    float worldToView[16], viewToClip[16];
};

__declspec(dllexport) const char* ngxb_message() { return message; }

// featurePath: folder holding nvngx_dlssd.dll; dataPath: writable folder for NGX logs.
__declspec(dllexport) int ngxb_init(void* cuContext, void* cuStream, const wchar_t* featurePath, const wchar_t* dataPath) {
    context = static_cast<CUcontext>(cuContext);
    stream = static_cast<CUstream>(cuStream);
    if (cuCtxSetCurrent(context) != CUDA_SUCCESS) { std::snprintf(message, sizeof(message), "cuCtxSetCurrent failed"); return 0; }
    const wchar_t* paths[1] = {featurePath};
    NVSDK_NGX_FeatureCommonInfo info{};
    info.PathListInfo.Path = paths;
    info.PathListInfo.Length = 1;
    if (!ok(NVSDK_NGX_CUDA_Init_with_ProjectID("3f5d2c1a-8b7e-4a69-9c2d-5e1f0a7b6c43", NVSDK_NGX_ENGINE_TYPE_CUSTOM, "1.0",
                                               dataPath, &info), "NGX CUDA init")) return 0;
    initialized = true;
    if (!ok(NVSDK_NGX_CUDA_GetCapabilityParameters(&params), "NGX capability query")) return 0;
    int available = 0, needsDriver = 0;
    NVSDK_NGX_Parameter_GetI(params, NVSDK_NGX_Parameter_SuperSamplingDenoising_Available, &available);
    NVSDK_NGX_Parameter_GetI(params, NVSDK_NGX_Parameter_SuperSamplingDenoising_NeedsUpdatedDriver, &needsDriver);
    if (!available) {
        int init = 0;
        NVSDK_NGX_Parameter_GetI(params, NVSDK_NGX_Parameter_SuperSamplingDenoising_FeatureInitResult, &init);
        std::snprintf(message, sizeof(message), "DLSS Ray Reconstruction unavailable (needs driver update: %d, init result 0x%08x)",
                      needsDriver, unsigned(init));
        return 0;
    }
    std::snprintf(message, sizeof(message), "DLSS Ray Reconstruction available");
    return 1;
}

// Render size DLSS recommends for an output size and quality mode (NVSDK_NGX_PerfQuality_Value),
// and the range it accepts for dynamic resolution.
__declspec(dllexport) int ngxb_optimal(unsigned outWidth, unsigned outHeight, int quality, unsigned* width, unsigned* height,
                                       unsigned* minW, unsigned* minH, unsigned* maxW, unsigned* maxH) {
    float sharpness = 0;
    return ok(NGX_DLSSD_GET_OPTIMAL_SETTINGS(params, outWidth, outHeight, NVSDK_NGX_PerfQuality_Value(quality),
                                             width, height, maxW, maxH, minW, minH, &sharpness), "DLSS optimal settings") ? 1 : 0;
}

__declspec(dllexport) void ngxb_release() {
    if (feature) NVSDK_NGX_CUDA_ReleaseFeature(feature);
    feature = nullptr;
}

__declspec(dllexport) int ngxb_create(unsigned width, unsigned height, unsigned outWidth, unsigned outHeight, int quality) {
    ngxb_release();
    NVSDK_NGX_CUDA_DLSSD_Create_Params create{};
    create.InCUContext = context;
    create.InCUStream = stream;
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
    for (const char* p : presets) NVSDK_NGX_Parameter_SetUI(params, p, preset);
    return ok(NGX_CUDA_CREATE_DLSSD_EXT(&feature, params, &create), "DLSS-RR create") ? 1 : 0;
}

__declspec(dllexport) int ngxb_evaluate(const NgxbInputs* in) {
    if (!feature) { std::snprintf(message, sizeof(message), "DLSS-RR feature not created"); return 0; }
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
    return ok(NGX_CUDA_EVALUATE_DLSSD_EXT(feature, params, &eval), "DLSS-RR evaluate") ? 1 : 0;
}

__declspec(dllexport) void ngxb_shutdown() {
    ngxb_release();
    if (params) NVSDK_NGX_CUDA_DestroyParameters(params);
    params = nullptr;
    if (initialized) NVSDK_NGX_CUDA_Shutdown();
    initialized = false;
}
}
