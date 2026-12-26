#pragma once
// Included by host.cpp so the query bridge shares the existing exception,
// camera, atlas, program and CUDA-context checks. Photos own independent
// renderers. A cinema session borrows its already uploaded frame, avoiding
// an atlas and acceleration-structure rebuild. No handle is a native address.
namespace {
std::mutex queryMutex;
std::map<jlong,Renderer*> queryScenes;
jlong nextScene=1;

template<class Fn> void withOffline(JNIEnv* env,jlong id,Fn&& f) noexcept {
    if(id<0) {
        jniCall(env,[&] {
            require(offlineActive && activeFrame==id,"ray frame is closed");
            CurrentContext current(offlineActive->gpu.context);
            f(*offlineActive);
        },offlineMutex);
        return;
    }
    jniCall(env,[&] {
        const auto it=queryScenes.find(id);
        require(id>0 && it!=queryScenes.end(),"ray scene is closed");
        CurrentContext current(it->second->gpu.context);
        f(*it->second);
    },queryMutex);
}

OfflineParams raySettings(JNIEnv* env,jint medium,jfloatArray values,const CameraBlock& camera) {
    const int count=values?env->GetArrayLength(values):0;
    require(count==8 || count==14,"invalid query options");
    float v[14]{};
    env->GetFloatArrayRegion(values,0,count,v);
    for(float x:v) require(std::isfinite(x),"non-finite query option");
    require(v[3]>=0 && v[3]<=10 && std::abs(v[4])<=1.e6f && v[5]>=.01f && v[5]<=1.e6f &&
            std::abs(v[6])<=.98f && v[7]>=0 && v[7]<=10,"invalid query medium");
    OfflineParams o{};
    o.strict=1; o.waterGuide=4; o.rrDepth=3; o.lightSamples=1; o.bsdfSplits=1; o.filterRadius=.5f;
    o.dispersion=v[0]!=0; o.waterDispersion=v[1]!=0; o.volumes=v[2]!=0;
    o.fogDensity=v[3]; o.fogHeight=v[4]; o.fogFalloff=v[5]; o.fogAnisotropy=v[6];
    o.waterTurbidity=v[7]; o.cameraMedium=unsigned(medium); o.candidate=-1;
    if(count==14) o.previousLens=o.lens=cameraLens(v+9,camera,v[8]);
    return o;
}

void querySections(JNIEnv* env,Renderer& r,jintArray metadata,jobjectArray data) {
    require(data && metadata,"missing query geometry");
    const int n=env->GetArrayLength(data);
    require(n<=(1<<24) && env->GetArrayLength(metadata)==4*n,"invalid section table");
    std::vector<jint> entries(4*n);
    if(n) env->GetIntArrayRegion(metadata,0,4*n,entries.data());
    require(!env->ExceptionCheck(),"cannot read query geometry");
    for(int i=0;i<n;++i) {
        const jint* row=entries.data()+4*i;
        const int count=row[3];
        require(count>=0 && count<=(1<<20),"invalid section quad count");
        if(!count) continue;
        const auto b=env->GetObjectArrayElement(data,i);
        const auto* q=static_cast<const Quad*>(direct(env,b,size_t(count)*sizeof(Quad)));
        r.setSection({row[0],row[1],row[2]},q,unsigned(count));
        env->DeleteLocalRef(b);
    }
}
} // namespace

extern "C" {
JNIEXPORT jlong JNICALL Java_dev_spectralgi_api_RayScene_create(JNIEnv* env,jclass,
        jdouble ox,jdouble oz,jfloatArray camera,jint medium,jfloatArray settings,
        jint aw,jint ah,jint rows,jobject atlas,jobject spec,jobject normal,
        jint hw,jint hh,jfloatArray hdri,jintArray sections,jobjectArray quads) {
    jlong handle=0;
    jniCall(env,[&] {
        require(camera && env->GetArrayLength(camera)>=32,"incomplete ray scene camera");
        weather::Record field{};
        const auto c=readCamera(env,camera,&field);
        const auto o=raySettings(env,medium,settings,c);
        checkAtlas(aw,ah);
        require(rows>=0 && rows<=ah && bool(spec)==bool(normal),"invalid texture table");
        require(nextScene<std::numeric_limits<jlong>::max(),"ray scene handles exhausted");
        ProgramImage pipeline,programs;
        {
            std::lock_guard<std::mutex> lock(programMutex);
            pipeline=pipelineCode;
            programs=offlineCode;
        }
        require(bool(programs),"offline programs are not loaded");
        Renderer* r=createRenderer(pipeline,programs);
        try {
            CurrentContext current(r->gpu.context);
            r->setOrigin(ox,oz);
            const size_t bytes=size_t(aw)*ah*4;
            r->setAtlas(aw,ah,static_cast<const unsigned char*>(direct(env,atlas,bytes)));
            r->setAtlasRows(rows);
            if(spec) r->setPbr(aw,ah,static_cast<const unsigned char*>(direct(env,spec,bytes)),
                               static_cast<const unsigned char*>(direct(env,normal,bytes)));
            installDome(env,*r,hw,hh,hdri);
            querySections(env,*r,sections,quads);
            r->install(readGraphics(env,camera,c),c,field);
            r->prepareOffline(1,1,o,c,c,true,false,true);
            queryScenes.emplace(nextScene,r);
            handle=nextScene++;
        } catch(...) {
            CurrentContext current(r->gpu.context);
            delete r;
            throw;
        }
    },queryMutex);
    return handle;
}

JNIEXPORT void JNICALL Java_dev_spectralgi_api_RayScene_submit(JNIEnv* env,jclass,
        jlong id,jint count,jobject inputs,jobject outputs) {
    withOffline(env,id,[&](Renderer& r) {
        require(count>0 && unsigned(count)<=ray::batchLimit,"invalid number of rays");
        const auto* in=static_cast<const ray::Input*>(direct(env,inputs,count*sizeof(ray::Input)));
        auto* out=static_cast<ray::Output*>(direct(env,outputs,count*sizeof(ray::Output)));
        r.queryRays(in,out,unsigned(count));
    });
}

JNIEXPORT jint JNICALL Java_dev_spectralgi_api_RayScene_resolvedMedium(JNIEnv* env,jclass,jlong id) {
    jint medium=0;
    withOffline(env,id,[&](Renderer& r) { medium=jint(r.frameMedium()); });
    return medium;
}

JNIEXPORT jfloatArray JNICALL Java_dev_spectralgi_api_RayScene_rules(JNIEnv* env,jclass,jlong id) {
    jfloatArray result=nullptr;
    withOffline(env,id,[&](Renderer& r) {
        const auto table=r.wavelengthRules();
        result=env->NewFloatArray(jsize(table.size()));
        if(result) env->SetFloatArrayRegion(result,0,jsize(table.size()),table.data());
    });
    return result;
}

JNIEXPORT void JNICALL Java_dev_spectralgi_api_RayScene_traceWaterPath(JNIEnv* env,jclass,jlong id,
        jint w,jint h,jobject data) {
    withOffline(env,id,[&](Renderer& r) {
        r.offlineWaterPath(pixels(env,data,imageBytes(w,h,1)),w,h);
    });
}

JNIEXPORT jboolean JNICALL Java_dev_spectralgi_api_RayScene_weather(JNIEnv* env,jclass,jlong id,
        jint w,jint h,jobject layer) {
    bool active=false;
    withOffline(env,id,[&](Renderer& r) {
        float* ptr=pixels(env,layer,imageBytes(w,h,4));
        active=r.offlinePrecipitation(ptr,w,h);
    });
    return active?JNI_TRUE:JNI_FALSE;
}

JNIEXPORT void JNICALL Java_dev_spectralgi_api_RayScene_release(JNIEnv* env,jclass,jlong id) {
    if(id<0) {
        jniCall(env,[&] { if(activeFrame==id) activeFrame=0; },offlineMutex);
        return;
    }
    jniCall(env,[&] {
        const auto it=queryScenes.find(id);
        if(it==queryScenes.end()) return;
        CurrentContext current(it->second->gpu.context);
        delete it->second;
        queryScenes.erase(it);
    },queryMutex);
}
}
