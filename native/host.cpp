// JNI boundary. Live and offline calls have independent locks and CUDA streams.
#include "renderer.h"
#include "runtime_library.h"
#include "oidn.h"
#include <jni.h>

using namespace sgi;
namespace {
DisplayOptions options;
// Keep immutable module images alive for the duration of a cold compile, without locking the other renderer.
std::mutex programMutex;
ProgramImage pipelineCode, offlineCode;
ProgramImage readProgram(JNIEnv* env,jbyteArray code,jsize limit=128<<20) {
    require(code!=nullptr,"missing renderer program");
    const jsize size=env->GetArrayLength(code);
    require(size>0 && size<limit,"invalid renderer program size");
    auto image=std::make_shared<ProgramData>(size_t(size));
    env->GetByteArrayRegion(code,0,size,reinterpret_cast<jbyte*>(image->storage.data()));
    require(!env->ExceptionCheck(),"could not read renderer program");
    return image;
}

ProgramImage mappedProgram(JNIEnv* env,jobject buffer,jlong limit) {
    if(!buffer) return {};
    const auto size=env->GetDirectBufferCapacity(buffer);
    require(size>0 && size<limit,"invalid mapped renderer program size");
    const auto* data=static_cast<const char*>(env->GetDirectBufferAddress(buffer));
    require(data!=nullptr,"renderer program must be a direct buffer");
    return std::make_shared<ProgramData>(std::string_view(data,size_t(size)));
}

Renderer* createRenderer(const ProgramImage& code,const ProgramImage& offline={}) {
    require(bool(code),"SpectralGI has not been initialized");
    auto next=std::make_unique<Renderer>();
    try {
        next->gpu.open();
        CurrentContext current(next->gpu.context);
        next->initialize(code, bool(offline));
        if (offline) next->initializeOffline(offline);
        return next.release();
    } catch (...) {
        if (next->gpu.context) {
            CurrentContext current(next->gpu.context);
            next.reset();
        }
        throw;
    }
}


// Radiance RGBE (.hdr): flat and adaptive run-length scanlines, "-Y H +X W" layout.
std::vector<float> readHdr(const std::wstring& path,int& width,int& height) {
    FILE* file=_wfopen(path.c_str(),L"rb");
    require(file!=nullptr,"cannot open HDRI file");
    std::unique_ptr<FILE,int(*)(FILE*)> guard(file,&std::fclose);
    char line[512];
    require(std::fgets(line,sizeof(line),file) && std::strncmp(line,"#?",2)==0,"not a Radiance HDR file");
    bool rgbe=true;
    while (std::fgets(line,sizeof(line),file) && line[0]!='\n' && line[0]!='\r')
        if (std::strncmp(line,"FORMAT=",7)==0) rgbe=std::strstr(line,"32-bit_rle_rgbe")!=nullptr;
    require(rgbe,"only 32-bit_rle_rgbe HDR files are supported");
    require(std::fgets(line,sizeof(line),file) && std::sscanf(line,"-Y %d +X %d",&height,&width)==2,
            "unsupported HDR orientation (expected -Y H +X W)");
    require(width>0 && height>0 && width<=16384 && height<=16384,"invalid HDR dimensions");
    std::vector<float> out(size_t(width)*height*3);
    std::vector<unsigned char> row(size_t(width)*4);
    for (int y=0;y<height;++y) {
        int c0=std::fgetc(file),c1=std::fgetc(file),c2=std::fgetc(file),c3=std::fgetc(file);
        require(c3!=EOF,"truncated HDR file");
        if (c0==2 && c1==2 && ((c2<<8)|c3)==width && width>=8 && width<32768) {
            for (int ch=0;ch<4;++ch) for (int x=0;x<width;) {
                int count=std::fgetc(file);
                require(count!=EOF && count!=0,"corrupt HDR run");
                if (count>128) {
                    count-=128;
                    int value=std::fgetc(file);
                    require(value!=EOF && x+count<=width,"corrupt HDR run");
                    while (count--) row[size_t(x++)*4+ch]=static_cast<unsigned char>(value);
                } else {
                    require(x+count<=width,"corrupt HDR run");
                    while (count--) {
                        int value=std::fgetc(file);
                        require(value!=EOF,"truncated HDR file");
                        row[size_t(x++)*4+ch]=static_cast<unsigned char>(value);
                    }
                }
            }
        } else {
            row[0]=static_cast<unsigned char>(c0); row[1]=static_cast<unsigned char>(c1);
            row[2]=static_cast<unsigned char>(c2); row[3]=static_cast<unsigned char>(c3);
            require(std::fread(row.data()+4,1,row.size()-4,file)==row.size()-4,"truncated HDR file");
        }
        for (int x=0;x<width;++x) {
            const unsigned char* p=row.data()+size_t(x)*4;
            const float f=p[3] ? std::ldexp(1.0f,int(p[3])-136) : 0.0f;
            float* o=out.data()+3*(size_t(y)*width+x);
            o[0]=p[0]*f; o[1]=p[1]*f; o[2]=p[2]*f;
        }
    }
    return out;
}

std::mutex apiMutex;
Renderer* active{};
template<class Fn> void checkedCall(JNIEnv* env, Fn&& f) noexcept {
    try {
        f();
    } catch (const std::exception& e) {
        if (!env->ExceptionCheck()) {
            jclass type=env->FindClass("java/lang/IllegalStateException");
            if (type) env->ThrowNew(type,e.what());
        }
    } catch (...) {
        if (!env->ExceptionCheck()) {
            jclass type=env->FindClass("java/lang/IllegalStateException");
            if (type) env->ThrowNew(type,"unknown native OptiX failure");
        }
    }
}
template<class Fn> void jniCall(JNIEnv* env, Fn&& f, std::mutex& mutex=apiMutex) noexcept {
    checkedCall(env,[&] {
        std::lock_guard<std::mutex> guard(mutex);
        f();
    });
}
template<class Fn> void withRenderer(JNIEnv* env, Fn&& f) noexcept {
    jniCall(env,[&] {
        require(active!=nullptr,"SpectralGI has not been initialized");
        CurrentContext current(active->gpu.context);
        f(*active);
    });
}
void* direct(JNIEnv* env,jobject buffer,size_t required) {
    require(buffer!=nullptr,"native input must be a direct ByteBuffer");
    const auto capacity=env->GetDirectBufferCapacity(buffer);
    require(capacity>=0 && static_cast<uint64_t>(capacity)>=required,"direct ByteBuffer is too small");
    auto* data=env->GetDirectBufferAddress(buffer);
    require(data!=nullptr,"direct ByteBuffer has no address");
    return data;
}

size_t imageBytes(int w,int h,int channels) {
    require(w>0 && h>0 && w<=32768 && h<=32768,"invalid image dimensions");
    return size_t(w)*h*channels*sizeof(float);
}

float* pixels(JNIEnv* env,jobject b,size_t bytes) {
    return b ? static_cast<float*>(direct(env,b,bytes)) : nullptr;
}

std::vector<float> readWaterPath(JNIEnv* env,jfloatArray guide,int w,int h) {
    if(!guide) return {};
    const auto n=jsize(imageBytes(w,h,1)/sizeof(float));
    require(env->GetArrayLength(guide)==n,"expected one water distance per pixel");
    std::vector<float> values(static_cast<size_t>(n));
    env->GetFloatArrayRegion(guide,0,n,values.data());
    for(float v:values) require(v>=0.f && v<=64.f,"water path must be in [0,64]");
    return values;
}

void checkAtlas(int w,int h) {
    require(w>0 && h>0 && w<=32768 && h<=32768 && uint64_t(w)*h<=(1ull<<28),"invalid atlas dimensions");
}


Oidn oidn;
// ---- offline renderer JNI (own instance and lock, so a queue thread does not stall the game's frames)
std::mutex offlineMutex;
Renderer* offlineActive{};
// Independent RayScene handles are positive. A negative handle borrows the
// queue's prepared frame. Only one may be outstanding, under offlineMutex.
jlong activeFrame{}, nextFrame=-1;
template<class Fn> void withOffline(JNIEnv* env, Fn&& f, bool create=true) noexcept {
    jniCall(env,[&] {
        require(!activeFrame,"offline frame is in use by an integrator");
        if (!offlineActive) {
            if (!create) return;
            ProgramImage pipeline,programs;
            {
                std::lock_guard<std::mutex> lock(programMutex);
                pipeline=pipelineCode;
                programs=offlineCode;
            }
            require(bool(programs),"offline.ptx has not been loaded");
            offlineActive=createRenderer(pipeline,programs);
        }
        CurrentContext current(offlineActive->gpu.context);
        f(*offlineActive);
    },offlineMutex);
}

// Version 1 + a presence mask. readCamera validates the declared size
// and each component before graphicsOffset is used to decode a pack.
int graphicsOffset(const CameraBlock& c) {
    return c[C_OPTIONS]==OPTION_TAG?C_OPTIONS+int(c[C_OPTIONS+2]):C_OPTIONS;
}

graphics::Archive readGraphics(JNIEnv* env,jfloatArray values,const CameraBlock& c) {
    graphics::Archive program;
    const int offset=graphicsOffset(c);
    const int n=values?env->GetArrayLength(values)-offset:0;
    if(n<=0) return program;
    require(n<=4*graphics::MAX_WORDS && n%4==0,"invalid graphics extension length");
    std::vector<float> body(n);
    env->GetFloatArrayRegion(values,offset,n,body.data());
    require(!env->ExceptionCheck(),"cannot read graphics extension");
    static_assert(sizeof(F4)==4*sizeof(float));
    program.words.resize(n/4);
    std::memcpy(program.words.data(),body.data(),n*sizeof(float));
    program.verify();
    return program;
}

void installDome(JNIEnv* env,Renderer& r,int w,int h,jfloatArray rgb) {
    if (!rgb || w<=0 || h<=0) { r.setHdriNormalized(0,0,nullptr); return; }
    require(w<=16384 && h<=16384 && size_t(env->GetArrayLength(rgb))>=size_t(w)*h*3,"invalid HDRI dimensions or data length");
    std::vector<float> v(size_t(w)*h*3);
    env->GetFloatArrayRegion(rgb,0,jsize(v.size()),v.data());
    std::vector<F4> img(size_t(w)*h);
    for (size_t i=0;i<img.size();++i) img[i]={v[3*i],v[3*i+1],v[3*i+2],0.f};
    r.setHdriNormalized(w,h,img.data());
}

// Both local arrays are bounded by the declared weather record. Verify
// every kernel even on routes which only need the graphics pack offset.
static void readVolumes(JNIEnv* env,jfloatArray values,int start,int size,
                        std::vector<weather::FogVolume>* out) {
    if(!size) return;
    float encoded[weather::MaxVolumes*weather::VolumeSize];
    env->GetFloatArrayRegion(values,start,size,encoded);
    require(!env->ExceptionCheck(),"cannot read volume data");
    if(out) out->reserve(size/weather::VolumeSize);
    for(int i=0;i<size;i+=weather::VolumeSize) {
        weather::FogVolume volume;
        std::copy_n(encoded+i,volume.size(),volume.begin());
        require(weather::validVolume(volume),"invalid volume");
        if(out) out->push_back(volume);
    }
}

CameraBlock readCamera(JNIEnv* env,jfloatArray values,weather::Record* record=nullptr) {
    CameraBlock c{};
    if (!values) return c;
    const jsize length=env->GetArrayLength(values);
    const jsize n=std::min<jsize>(length,C_FOG);
    env->GetFloatArrayRegion(values,0,n,c.data());
    require(!env->ExceptionCheck(),"cannot read camera");
    if(c[C_OPTIONS]==OPTION_TAG) {
        const float v=c[C_OPTIONS+1],size=c[C_OPTIONS+2];
        constexpr int maxFlags=weather::Region|weather::HeightLayer|weather::LocalVolumes|weather::SnowCoating|
                               weather::Bubbles|weather::LunarSize|OPT_DARK_ADAPTATION|OPT_DAYLIGHT_BALANCE;
        constexpr int maxSize=CAMERA_FLOATS-C_OPTIONS+climate::Floats+weather::BubbleHeader+
                              2*weather::MaxVolumes*weather::VolumeSize;
        require(n==C_FOG && v>=OPTION_VERSION && v<=OPTION_VERSION+maxFlags && std::floor(v)==v &&
                size>=C_FOG-C_OPTIONS && size<=maxSize && std::floor(size)==size,
                "invalid environment extension");
        const int flags=int(v-OPTION_VERSION),end=graphicsOffset(c);
        const int layer=C_FOG+((flags&weather::Region)?climate::Floats:0);
        const int snow=layer+((flags&weather::HeightLayer)?C_SNOW-C_FOG:0);
        const int disc=snow+((flags&weather::SnowCoating)?C_MOON_OM-C_SNOW:0);
        int start=disc+((flags&weather::LunarSize)?1:0);
        require(length>=end && start<=end,"truncated weather record");
        if(flags&weather::LunarSize) {
            float degrees;
            env->GetFloatArrayRegion(values,disc,1,&degrees);
            require(!env->ExceptionCheck() && degrees>=.1f && degrees<=6.5f,"invalid lunar diameter");
            const double s=std::sin(double(degrees)*(3.141592653589793/720.));
            c[C_MOON_OM]=float(2*s*s);
        }
        if(flags&weather::Bubbles) {
            require(end-start>=weather::BubbleHeader,"incomplete bubble header");
            float header[weather::BubbleHeader]{};
            env->GetFloatArrayRegion(values,start,weather::BubbleHeader,header);
            const float falls=header[0],wake=header[1],count=header[2];
            require(!env->ExceptionCheck() && falls>=0.f && falls<=4.f && wake>=0.f && wake<=4.f &&
                    count>=0.f && count<=weather::MaxVolumes && count==std::floor(count) &&
                    (falls>0.f || wake>0.f || count>0.f),"invalid bubble field");
            start+=weather::BubbleHeader;
            const int floats=int(count)*weather::VolumeSize;
            require(end-start>=floats,"incomplete bubble volumes");
            if(record) {
                record->bubbles.falls=falls;
                record->bubbles.wake=wake;
            }
            readVolumes(env,values,start,floats,record?&record->bubbles.volumes:nullptr);
            start+=floats;
        }
        const int tail=end-start;
        require(((flags&weather::LocalVolumes)?
                tail>0 && tail<=weather::MaxVolumes*weather::VolumeSize && tail%weather::VolumeSize==0:tail==0),
                "invalid weather record length");
        if(flags&weather::HeightLayer) {
            env->GetFloatArrayRegion(values,layer,C_SNOW-C_FOG,c.data()+C_FOG);
            require(!env->ExceptionCheck() && c[C_FOG]>0.f && c[C_FOG]<=10.f &&
                    std::abs(c[C_FOG_Y])<=1.e6f && c[C_FOG_SCALE]>=.01f && c[C_FOG_SCALE]<=1.e6f &&
                    std::abs(c[C_FOG_G])<=.98f,"invalid height fog");
        }
        if(flags&weather::SnowCoating) {
            env->GetFloatArrayRegion(values,snow,C_MOON_OM-C_SNOW,c.data()+C_SNOW);
            require(!env->ExceptionCheck() && c[C_SNOW]>0.f && c[C_SNOW]<=8.f &&
                    c[C_GRAIN_RADIUS]>=40.f && c[C_GRAIN_RADIUS]<=2000.f,"invalid snow coating");
        }
        if(flags&weather::Region) {
            float encoded[climate::Floats];
            env->GetFloatArrayRegion(values,C_FOG,climate::Floats,encoded);
            climate::Field scratch;
            auto& field=record?record->precipitation:scratch;
            require(!env->ExceptionCheck() && field.decode(encoded),"invalid precipitation field");
        }
        readVolumes(env,values,start,tail,record?&record->volumes:nullptr);
        require(c[C_WHITECAPS]>=0.f && c[C_WHITECAPS]<=3.f,"invalid whitecap strength");
        const float phase=c[C_DROPLETS];
        require(phase==0.f || (phase>=6.f && phase<=14.f) ||
                (phase<=ICE_PROFILE && phase>=ICE_PROFILE-1.f),"invalid cloud phase profile");
        require(c[C_OFFSET]==0.f || c[C_OFFSET]==1.f,"invalid wind displacement tag");
        if(c[C_OFFSET]!=0.f) {
            for(int k:{C_OFFSET_X,C_OFFSET_Z})
                require(std::abs(c[k+1])<=512.f && std::abs(double(c[k])+c[k+1])<=1.e10,"invalid wind displacement");
        }
        if(c[C_OFFSET]==0.f)
            for(int i=C_OFFSET_X;i<C_OFFSET_END;++i) require(c[i]==0.f,"inactive wind offset");
        require(c[C_CONVECTION]==0.f || c[C_CONVECTION]==1.f,"invalid cloud evolution");
        const float points=c[C_HULL];
        require(points==0 || (points>=2 && points<=HULL_POINTS && points==std::floor(points)),
                "invalid hull point count");
        if(points>0) {
            require(std::abs(c[C_HULL_LEVEL])<=1.e8f && c[C_HULL_AGE]>=0 && c[C_HULL_AGE]<=2.1f &&
                    c[C_HULL_STEP]>=.005f && c[C_HULL_STEP]<=.3f && c[C_HULL_GAIN]>0 && c[C_HULL_GAIN]<=3,
                    "invalid hull dynamics");
            for(int i=0;i<2*int(points);++i) require(std::abs(c[C_HULL_PATH+i])<=1.e8f,"hull outside world");
        }
        for(int i=points>0?C_HULL_PATH+2*int(points):C_HULL+1;i<C_FOG;++i)
            require(c[i]==0.f,"unsupported environment field");
    } else {
        // Old programs start at 128. Never treat their first instructions as
        // options or compare them as camera motion in the temporal filters.
        std::fill(c.begin()+C_OPTIONS,c.end(),0.f);
    }
    const int offset=graphicsOffset(c);
    require(length<=offset+4*graphics::MAX_WORDS,"camera extension too large");
    for (float f:c) require(std::isfinite(f),"non-finite camera field");
    require(std::abs(c[0])<=1.e8f && std::abs(c[1])<=1.e8f && std::abs(c[2])<=1.e8f,"camera position outside world");
    require(c[C_RADIUS]>=0 && c[C_RADIUS]<=1.e8f,"invalid coverage radius");
    require(c[C_HORIZON]>=0.f && c[C_HORIZON]<=65536.f,"invalid horizon distance");
    for(int ch=0;ch<3;ch++) require(c[C_GROUND+ch]>=0.f && c[C_GROUND+ch]<=1.f,"invalid ground reflectance");
    for(int i=0;i<HORIZON_RANGES;i++) require(c[C_RANGES+i]>=0.f && c[C_RANGES+i]<=65536.f,"invalid horizon sector");
    require(c[C_FEATURES]>=0 && c[C_FEATURES]<FEATURE_LIMIT && std::floor(c[C_FEATURES])==c[C_FEATURES] && c[C_WAKE_COUNT]>=0 &&
            c[C_WAKE_COUNT]<=MAX_WAKES && std::floor(c[C_WAKE_COUNT])==c[C_WAKE_COUNT],
            "invalid environment flags or impact count");
    if (c[C_STRIKE_POWER]!=0.f) {
        for (int i=C_STRIKE;i<=C_STRIKE_TOP;i++)
            require(std::abs(c[i])<=1.e6f,"lightning outside world");
        require(c[C_STRIKE_POWER]>0.f && c[C_STRIKE_POWER]<=8191.f && c[C_STRIKE_SEED]>=0.f &&
                c[C_STRIKE_SEED]<=8388607.f, "invalid lightning radiance or seed");
    }
    for (int i=0;i<int(c[C_WAKE_COUNT]);++i) {
        const float* p=c.data()+C_WAKES+WAKE_STRIDE*i;
        require(std::abs(p[0])<=1.e8f && std::abs(p[1])<=1.e8f && std::abs(p[2])<=1.e8f &&
                std::abs(p[3])<=1.e6f, "water impact outside world or time range");
    }
    return c;
}

// The game fixes the picture angle. Hold the image distance b fixed at
// this angle and solve 1/f = 1/b + 1/D before applying the f-number.
// s holds f-number, sensor width, blade count, angle and squeeze.
static Lens cameraLens(const float* s,const CameraBlock& c,float focus) {
    if (s[0]==0.f) return {};
    require(focus>=.01f && focus<=1000000.f,"focus must be 0.01 to 1000000 blocks");
    require(s[0]>=.1f && s[0]<=128.f,"f-number must be 0.1 to 128");
    require(s[1]>=1.f && s[1]<=300.f,"sensor width must be 1 to 300 mm");
    require(s[2]==0.f || (s[2]>=3.f && s[2]<=16.f && s[2]==int(s[2])),"use 0 or 3 to 16 blades");
    require(std::abs(s[3])<=360.f && s[4]>=.125f && s[4]<=8.f,"invalid lens rotation or squeeze");
    require(c[12]>0 && c[13]>0,"lens requires a positive field of view and aspect ratio");
    const double invFocal=2000.*c[12]*c[13]/s[1]+1./focus;
    const float r=float(.5/(s[0]*invFocal)), stretch=std::sqrt(s[4]);
    return {1.f/focus,r*stretch,r/stretch,s[3]*.01745329252f,int(s[2])};
}
} // namespace

#include "ray_scene_jni.h"

extern "C" {
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_celestialData(JNIEnv* env,jclass,jbyteArray stars,jbyteArray moon,jbyteArray galaxy) {
    jniCall(env,[&] {
        const auto data=readProgram(env,stars),surface=readProgram(env,moon);
        const auto light=readProgram(env,galaxy);
        installCelestialData(data->bytes.data(),data->bytes.size(),surface->bytes.data(),surface->bytes.size(),
                             light->bytes.data(),light->bytes.size());
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_registerMapped(JNIEnv* env,jclass,jobject live,jobject offline,jboolean start) {
    jniCall(env,[&] {
        auto pipeline=mappedProgram(env,live,128<<20),programs=mappedProgram(env,offline,192<<20);
        require(pipeline || programs,"missing program mapping");
        if(start) {
            require(!active && pipeline,"live renderer already initialized or missing a program");
            active=createRenderer(pipeline);
            std::lock_guard<std::mutex> lock(programMutex);
            pipelineCode=std::move(pipeline);
        } else {
            if(pipeline) pipelineCode=std::move(pipeline);
            if(programs) offlineCode=std::move(programs);
        }
    },start?apiMutex:programMutex);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_init(JNIEnv* env,jclass,jbyteArray code) {
    jniCall(env,[&] {
        require(!active,"SpectralGI has already been initialized");
        const auto pipeline=readProgram(env,code);
        active=createRenderer(pipeline);
        std::lock_guard<std::mutex> lock(programMutex);
        pipelineCode=pipeline;
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_atlas(JNIEnv* env,jclass,jint w,jint h,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        checkAtlas(w,h);
        auto* data=static_cast<const unsigned char*>(direct(env,buffer,size_t(w)*h*4));
        r.setAtlas(w,h,data);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_atlasReserved(JNIEnv* env,jclass,jint w,jint h,jint extra,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        checkAtlas(w,h);
        require(extra>=0 && extra<=32768-h,"invalid entity atlas reservation");
        checkAtlas(w,h+extra);
        r.setAtlas(w,h,static_cast<const unsigned char*>(direct(env,buffer,size_t(w)*h*4)),extra);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_copyAlbedo(JNIEnv* env,jclass,jint width,jint height,
        jint x,jint y,jint w,jint h,jint step,jobject output) {
    withRenderer(env,[&](Renderer& r) {
        checkAtlas(width,height);
        require(w>0 && h>0 && w<=width && h<=height && step>0 && step<=32768,"invalid albedo sample size");
        const size_t bytes=4*size_t(1+(w-1)/step)*(1+(h-1)/step);
        r.copyAlbedo(width,height,x,y,w,h,step,static_cast<unsigned char*>(direct(env,output,bytes)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_copyPbr(JNIEnv* env,jclass,jint w,jint h,jobject spec,jobject normal) {
    withRenderer(env,[&](Renderer& r) {
        checkAtlas(w,h);
        const size_t bytes=size_t(w)*h*4;
        r.copyPbr(w,h,static_cast<unsigned char*>(direct(env,spec,bytes)),
                      static_cast<unsigned char*>(direct(env,normal,bytes)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_atlasRegion(JNIEnv* env,jclass,jint x,jint y,jint w,jint h,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        require(w>0 && h>0 && w<=32768 && h<=32768 && x>=0 && y>=0,"invalid atlas region");
        auto* data=static_cast<const unsigned char*>(direct(env,buffer,size_t(w)*h*4));
        r.updateAtlas(x,y,w,h,data);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_atlasFrame(JNIEnv* env,jclass,jint x,jint y,jint w,jint h,jint stride,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        require(w>0 && h>0 && w<=32768 && h<=32768 && x>=0 && y>=0 && stride>=w && stride<=32768,
                "invalid atlas frame");
        // A sub-frame at the lower right ends on its final pixel, without trailing padding.
        const size_t bytes=4*(size_t(stride)*(h-1)+w);
        auto* data=static_cast<const unsigned char*>(direct(env,buffer,bytes));
        r.updateAtlas(x,y,w,h,data,size_t(stride)*4);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_uploadDetailRows(JNIEnv* env,jclass,jint x,jint y,jint side,jobject buffer,jint first,jint rows) {
    withRenderer(env,[&](Renderer& r) {
        require(side==256 || side==512 || side==1024,"invalid detail sprite size");
        r.uploadDetail(x,y,side,static_cast<const unsigned char*>(direct(env,buffer,size_t(side)*side*12)),first,rows);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_section(JNIEnv* env,jclass,jint x,jint y,jint z,jobject buffer,jint count) {
    withRenderer(env,[&](Renderer& r) {
        require(count>=0 && count<=(1<<20),"invalid section quad count");
        auto* data=count ? static_cast<const Quad*>(direct(env,buffer,size_t(count)*sizeof(Quad))) : nullptr;
        r.setSection({x,y,z},data,unsigned(count));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_landscape(JNIEnv* env,jclass,jint x,jint z,jobject buffer,jint count) {
    withRenderer(env,[&](Renderer& r) {
        require(count>=0 && count<=(1<<16),"invalid landscape face count");
        auto* data=count ? static_cast<const landscape::Face*>(direct(env,buffer,size_t(count)*sizeof(landscape::Face))) : nullptr;
        r.setSection({x,LANDSCAPE_KEY_Y,z},nullptr,unsigned(count),data);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_terrainEdge(JNIEnv* env,jclass,jint x,jint z,jint side,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        require(side==0 || (side>=2 && side<=202),"invalid terrain edge size");
        auto* data=side ? static_cast<const unsigned char*>(direct(env,buffer,size_t(side)*side)) : nullptr;
        r.setTerrainEdge(x,z,side,data);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_sectionPrevious(JNIEnv* env,jclass,jint x,jint y,jint z,jobject buffer,jint count) {
    withRenderer(env,[&](Renderer& r) {
        require(count>=0 && count<=(1<<20),"invalid section quad count");
        auto* data=count ? static_cast<const float*>(direct(env,buffer,size_t(count)*12*sizeof(float))) : nullptr;
        r.setSectionPrevious({x,y,z},data,unsigned(count));
    });
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_frameMedium(JNIEnv* env,jclass,jboolean offline) {
    unsigned medium=0;
    auto read=[&](Renderer& r) { medium=r.frameMedium(); };
    if(offline) withOffline(env,read,false); else withRenderer(env,read);
    return jint(medium);
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_liveMediumAt(JNIEnv* env,jclass,jfloat x,jfloat y,jfloat z) {
    unsigned medium=0;
    withRenderer(env,[&](Renderer& r) {
        require(std::abs(x)<=1.e8f && std::abs(y)<=1.e8f && std::abs(z)<=1.e8f,"invalid medium probe");
        ProgramImage programs;
        { std::lock_guard<std::mutex> lock(programMutex); programs=offlineCode; }
        r.attachOfflinePrograms(std::move(programs));
        medium=r.mediumAt(x,y,z);
    });
    return jint(medium);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_remove(JNIEnv* env,jclass,jint x,jint y,jint z) {
    withRenderer(env,[&](Renderer& r) { r.remove({x,y,z}); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_reset(JNIEnv* env,jclass) {
    withRenderer(env,[&](Renderer& r) { r.reset(); });
}
JNIEXPORT jboolean JNICALL Java_dev_spectralgi_NativeBridge_prepareStageBits(JNIEnv* env,jclass,jint flags,jlong mask) {
    jboolean ready=JNI_FALSE;
    withRenderer(env,[&](Renderer& r) { ready=r.prepareLive(flags,graphics::Mask(mask))?JNI_TRUE:JNI_FALSE; });
    return ready;
}
JNIEXPORT jdouble JNICALL Java_dev_spectralgi_NativeBridge_renderAt(JNIEnv* env,jclass,jint pbo,jint w,jint h,jfloatArray source,jint flags,jint bounces,jint grid,jint medium) {
    double ms=0;
    withRenderer(env,[&](Renderer& r) {
        require(w>0 && h>0 && uint64_t(w)*h<=(1u<<25),"invalid frame dimensions");
        require(bounces>=1 && bounces<=32 && grid>=0 && grid<=2048,"invalid bounce count or photon grid");
        require(source!=nullptr && env->GetArrayLength(source)>=20,"camera needs at least 20 floats");
        weather::Record field{};
        const CameraBlock camera=readCamera(env,source,&field);
        r.install(readGraphics(env,source,camera),camera,field);
        r.display=options;
        const unsigned k=unsigned(medium)&255u;
        if(unsigned(medium)==Renderer::ProbeCamera) {
            ProgramImage programs;
            { std::lock_guard<std::mutex> lock(programMutex); programs=offlineCode; }
            r.attachOfflinePrograms(std::move(programs));
        } else require(!medium || k==1 || k==2 || k==3 || k==6,"unsupported camera medium");
        if (!env->ExceptionCheck()) ms=r.render(GLuint(pbo),w,h,camera,flags,bounces,grid,unsigned(medium));
    });
    return ms;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_hdri(JNIEnv* env,jclass,jstring path) {
    withRenderer(env,[&](Renderer& r) {
        require(path!=nullptr,"HDRI path is null");
        const jchar* chars=env->GetStringChars(path,nullptr);
        require(chars!=nullptr,"HDRI path is unreadable");
        std::wstring name(reinterpret_cast<const wchar_t*>(chars),size_t(env->GetStringLength(path)));
        env->ReleaseStringChars(path,chars);
        int w=0,h=0;
        auto pixels=readHdr(name,w,h);
        r.setHdri(w,h,pixels.data());
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_pbrAtlas(JNIEnv* env,jclass,jint w,jint h,jobject spec,jobject normal) {
    withRenderer(env,[&](Renderer& r) {
        checkAtlas(w,h);
        const size_t bytes=size_t(w)*h*4;
        r.setPbr(w,h,static_cast<const unsigned char*>(direct(env,spec,bytes)),
                 static_cast<const unsigned char*>(direct(env,normal,bytes)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_pbrTiles(JNIEnv* env,jclass,jint w,jint h,
        jintArray si,jobjectArray sb,jint sc,jintArray ni,jobjectArray nb,jint nc) {
    withRenderer(env,[&](Renderer& r) {
        checkAtlas(w,h);
        auto tiles=[&](jintArray ids,jobjectArray data,int pages) {
            int count=((w+15)/16)*((h+15)/16);
            require(ids && data && pages>0 && pages<=(1<<22) && env->GetArrayLength(ids)==count &&
                    env->GetArrayLength(data)==(pages+1023)/1024,"invalid material slab table");
            materialPage::Slabs map;
            map.ids.resize(count);
            map.pages=unsigned(pages);
            env->GetIntArrayRegion(ids,0,count,map.ids.data());
            require(!env->ExceptionCheck(),"cannot read material indices");
            const int slabs=(pages+1023)/1024;
            // Pin each direct buffer with a local reference until both uploads finish.
            require(env->EnsureLocalCapacity(slabs)==JNI_OK,"cannot retain material slabs");
            for (int i=0;i<slabs;++i) {
                auto b=env->GetObjectArrayElement(data,i);
                require(b!=nullptr,"missing material slab");
                map.data.push_back(static_cast<const unsigned char*>(direct(env,b,materialPage::Slabs::bytes)));
            }
            return map;
        };
        const auto spec=tiles(si,sb,sc);
        const auto normal=tiles(ni,nb,nc);
        r.setPbr(w,h,spec,normal);
    });
}
JNIEXPORT jfloat JNICALL Java_dev_spectralgi_NativeBridge_historyLength(JNIEnv* env,jclass) {
    float value=0;
    withRenderer(env,[&](Renderer& r) { value=r.historyLength(); });
    return value;
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_lightCount(JNIEnv* env,jclass) {
    int value=0;
    withRenderer(env,[&](Renderer& r) { value=r.lightCount(); });
    return value;
}
JNIEXPORT jlong JNICALL Java_dev_spectralgi_NativeBridge_lightRevision(JNIEnv* env,jclass) {
    jlong value=0;
    withRenderer(env,[&](Renderer& r) { value=static_cast<jlong>(r.lightRevision()); });
    return value;
}
JNIEXPORT jfloat JNICALL Java_dev_spectralgi_NativeBridge_exposure(JNIEnv* env,jclass) {
    float value=0;
    withRenderer(env,[&](Renderer& r) { value=r.exposure(); });
    return value;
}
JNIEXPORT jlong JNICALL Java_dev_spectralgi_NativeBridge_nightResponse(JNIEnv* env,jclass) {
    jlong bits=0;
    withRenderer(env,[&](Renderer& r) {
        const auto response=r.nightResponse();
        static_assert(sizeof(response)==sizeof(bits));
        std::memcpy(&bits,response.data(),sizeof(bits));
    });
    return bits;
}
// Light look strengths (post.cu display): bloom of strong light and the night look of weak light, 0 = off. Global (no
// renderer needed); read by every display pass.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_look(JNIEnv*,jclass,jfloat bloom,jfloat night) {
    std::lock_guard<std::mutex> guard(apiMutex);
    options.bloom=std::isfinite(bloom) ? std::clamp(float(bloom),0.f,4.f) : 0.f;
    options.night=std::isfinite(night) ? std::clamp(float(night),0.f,1.f) : 0.f;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_terrainFog(JNIEnv*,jclass,jfloat start,jfloat end,jboolean sphere,
                                                                    jfloat r,jfloat g,jfloat b,jfloat alpha,jfloat aerial) {
    std::lock_guard<std::mutex> guard(apiMutex);
    options.fog={};
    if (!(end>start) || !std::isfinite(end-start) || !std::isfinite(1.f/(end-start)) ||
        !std::isfinite(r) || !std::isfinite(g) || !std::isfinite(b) ||
        !std::isfinite(alpha) || !std::isfinite(aerial)) return;
    options.fog={start,1.f/(end-start),std::clamp(alpha,0.f,1.f),std::clamp(aerial,0.f,1.f),{r,g,b},sphere!=JNI_FALSE};
}
// Distance tiers of the real-time camera paths (Params.tierDistance): beyond `distance` blocks at most `bounces`
// scattering vertices; band = width of the coverage fade before camera[C_RADIUS]. Global like the light look.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_tiers(JNIEnv*,jclass,jfloat distance,jint bounces,jfloat band,jfloat lights) {
    std::lock_guard<std::mutex> guard(apiMutex);
    options.tierDistance=std::isfinite(distance) ? std::max(0.f,float(distance)) : 0.f;
    options.tierBounces=std::clamp(int(bounces),1,12);
    options.coverageBand=std::isfinite(band) ? std::max(0.f,float(band)) : 0.f;
    options.lightRange=std::isfinite(lights) ? std::clamp(float(lights),48.f,1024.f) : 48.f;
}
// Light look for photos and cinema frames (CPU, no renderer needed): linear radiance (3 floats per pixel) at an
// exposure -> display-relative linear colour with the same bloom and night look as the real-time display.
// Portable post hook. This operates on owned host memory, without a CUDA context or a render lock.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_programPostWater(JNIEnv* env,jclass,jfloatArray camera,jfloatArray rgb,
                                                                         jint w,jint h,jfloatArray guide) {
    checkedCall(env,[&] {
        require(rgb && w>0 && h>0 && uint64_t(w)*h*3<=uint64_t(env->GetArrayLength(rgb)),"invalid post image");
        const auto c=readCamera(env,camera);
        const auto code=readGraphics(env,camera,c);
        if (!(code.view.mask&(1u<<graphics::Post))) return;
        const auto view=code.bind(code.words.data(),c.data());
        const int n=w*h*3;
        std::vector<float> image(n);
        env->GetFloatArrayRegion(rgb,0,n,image.data());
        if (env->ExceptionCheck()) return;
        const auto water=readWaterPath(env,guide,w,h);
        offline::gradeImage(view,graphics::postView(c.data()),image.data(),w,h,water.empty()?nullptr:water.data());
        env->SetFloatArrayRegion(rgb,0,n,image.data());
    });
}
// Develop one image in native memory. Bloom, graphics pack and highlight treatment
// share one copy of the film. Invalid arrays fail before any allocation or write.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_developLensImage(JNIEnv* env,jclass,jfloatArray rgb,jint w,jint h,
        jfloat exposure,jfloat bloom,jfloat night,jfloatArray out,jfloatArray camera,jfloatArray guide,jbyteArray surfaces,jfloat spread) {
    checkedCall(env,[&] {
        if(w<=0 || h<=0 || !rgb || !out || uint64_t(w)*h*3>uint64_t(env->GetArrayLength(rgb))
                || uint64_t(w)*h*3>uint64_t(env->GetArrayLength(out))) {
            jclass type=env->FindClass("java/lang/IllegalArgumentException");
            if(type) env->ThrowNew(type,"lookImage: invalid size");
            return;
        }
        require(std::isfinite(exposure) && exposure>=0 && std::isfinite(bloom) && std::isfinite(night) &&
                std::isfinite(spread) && spread>=0,
                "lookImage: invalid settings");
        const auto c=readCamera(env,camera);
        const auto code=readGraphics(env,camera,c);
        const auto view=code.bind(code.words.data(),c.data());
        const jsize n=w*h*3;
        std::vector<float> image(static_cast<size_t>(n));
        env->GetFloatArrayRegion(rgb,0,n,image.data());
        if (env->ExceptionCheck()) return;
        const auto water=readWaterPath(env,guide,w,h);
        std::vector<jbyte> mask;
        if(surfaces) {
            const int bytes=(w*h+7)/8;
            require(env->GetArrayLength(surfaces)==bytes,"lookImage: invalid surface guide");
            mask.resize(bytes);
            env->GetByteArrayRegion(surfaces,0,bytes,mask.data());
            if(env->ExceptionCheck()) return;
        }
        offline::lookImage(image.data(),w,h,exposure,bloom,night,image.data(),view,c.data(),
                           water.empty()?nullptr:water.data(),mask.empty()?nullptr:mask.data(),spread);
        env->SetFloatArrayRegion(out,0,n,image.data());
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_readback(JNIEnv* env,jclass,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        void* data=direct(env,buffer,1);
        r.readback(data,static_cast<size_t>(env->GetDirectBufferCapacity(buffer)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_readbackFrame(JNIEnv* env,jclass,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        void* data=direct(env,buffer,1);
        r.readback(data,static_cast<size_t>(env->GetDirectBufferCapacity(buffer)),true);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_readLinear(JNIEnv* env,jclass,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        void* data=direct(env,buffer,1);
        r.readLinear(data,static_cast<size_t>(env->GetDirectBufferCapacity(buffer)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_copyReconstruction(JNIEnv* env,jclass,jobject buffer,jint w,jint h) {
    withRenderer(env,[&](Renderer& r) {
        r.readReconstructed(direct(env,buffer,imageBytes(w,h,3)),w,h);
    });
}
JNIEXPORT jintArray JNICALL Java_dev_spectralgi_NativeBridge_dlss(JNIEnv* env,jclass,jint outW,jint outH,jint quality) {
    jintArray result=nullptr;
    withRenderer(env,[&](Renderer& r) {
        int sizes[6]{};
        if (!r.configureDlss(outW,outH,quality,sizes)) return;
        result=env->NewIntArray(6);
        jint values[6];
        for (int i=0;i<6;++i) values[i]=sizes[i];
        if (result) env->SetIntArrayRegion(result,0,6,values);
    });
    return result;
}

// Offline rendering without the real-time renderer (title screen): only the programs the offline instance compiles.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineSetup(JNIEnv* env,jclass,jbyteArray pipeline,jbyteArray programs) {
    jniCall(env,[&] {
        auto p=readProgram(env,pipeline), o=readProgram(env,programs,192<<20);
        pipelineCode=std::move(p);
        offlineCode=std::move(o);
    },programMutex);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlinePtx(JNIEnv* env,jclass,jbyteArray code) {
    jniCall(env,[&] { offlineCode=readProgram(env,code,192<<20); },programMutex);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineReset(JNIEnv* env,jclass) {
    withOffline(env,[&](Renderer& r) { r.reset(); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineSection(JNIEnv* env,jclass,jint x,jint y,jint z,jobject quads,jint count) {
    withOffline(env,[&](Renderer& r) {
        require(count>=0 && count<=(1<<20),"invalid section quad count");
        if (count==0) { r.remove(Key{x,y,z}); return; }           // a recorded deletion (cinema replay)
        const auto* data=static_cast<const Quad*>(direct(env,quads,size_t(count)*sizeof(Quad)));
        r.setSection(Key{x,y,z},data,unsigned(count));
    });
}
// The real-time renderer's normalised HDRI: {width, height, r, g, b, ...} (null without one).
JNIEXPORT jfloatArray JNICALL Java_dev_spectralgi_NativeBridge_hdriData(JNIEnv* env,jclass) {
    jfloatArray out=nullptr;
    withRenderer(env,[&](Renderer& r) {
        int w=0,h=0; const std::vector<F4>& img=r.hdriImage(w,h);
        if (w<=0 || h<=0 || img.size()<size_t(w)*h) return;
        std::vector<float> v(2+size_t(w)*h*3);
        v[0]=float(w); v[1]=float(h);
        for (size_t i=0;i<size_t(w)*h;++i) { v[2+3*i]=img[i].x; v[3+3*i]=img[i].y; v[4+3*i]=img[i].z; }
        out=env->NewFloatArray(jsize(v.size()));
        if (out) env->SetFloatArrayRegion(out,0,jsize(v.size()),v.data());
    });
    return out;
}
// Captures contain a normalised dome. Applying the file-import scale a second time changes exposure.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_realtimeHdri(JNIEnv* env,jclass,jint w,jint h,jfloatArray rgb) {
    withRenderer(env,[&](Renderer& r) { installDome(env,r,w,h,rgb); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineHdri(JNIEnv* env,jclass,jint w,jint h,jfloatArray rgb) {
    withOffline(env,[&](Renderer& r) { installDome(env,r,w,h,rgb); });
}
// Real-time instance: block-atlas rows per unit v (live entity textures appended below it), 0 = the whole atlas.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_atlasRows(JNIEnv* env,jclass,jint rows) {
    withRenderer(env,[&](Renderer& r) { r.setAtlasRows(rows); });
}
// Offline instance: block-atlas rows per unit v (entity textures appended below it), 0 = the whole atlas.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineAtlasRows(JNIEnv* env,jclass,jint rows) {
    withOffline(env,[&](Renderer& r) { r.setAtlasRows(rows); });
}
// Offline instance: medium at a point (relative to the origin) of the uploaded scene: material word, 0 air.
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlineMediumAt(JNIEnv* env,jclass,jfloat x,jfloat y,jfloat z) {
    unsigned m=0;
    withOffline(env,[&](Renderer& r) { m=r.mediumAt(x,y,z); });
    return jint(m);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineAtlas(JNIEnv* env,jclass,jint w,jint h,jobject pixels) {
    withOffline(env,[&](Renderer& r) { checkAtlas(w,h); r.setAtlas(w,h,static_cast<const unsigned char*>(direct(env,pixels,size_t(w)*h*4))); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineAtlasRegion(JNIEnv* env,jclass,jint x,jint y,jint w,jint h,jobject pixels) {
    withOffline(env,[&](Renderer& r) {
        checkAtlas(w,h);
        r.updateEntityAtlas(x,y,w,h,static_cast<const unsigned char*>(direct(env,pixels,size_t(w)*h*4)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlinePbr(JNIEnv* env,jclass,jint w,jint h,jobject spec,jobject normal) {
    withOffline(env,[&](Renderer& r) {
        checkAtlas(w,h);
        r.setPbr(w,h,static_cast<const unsigned char*>(direct(env,spec,size_t(w)*h*4)),static_cast<const unsigned char*>(direct(env,normal,size_t(w)*h*4)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineOrigin(JNIEnv* env,jclass,jdouble x,jdouble z) {
    withOffline(env,[&](Renderer& r) { r.setOrigin(x,z); });
}
// settings: maxDepth, rrDepth, lightSamples, bsdfSplits, splitDepth, splitBudget, dispersion, waterDispersion,
// volumes, strict, fogDensity, fogHeight, fogFalloff, fogAnisotropy, waterTurbidity, filterRadius, clampRadiance, seed
static jobject beginFrame(JNIEnv* env,jint w,jint h,jfloatArray settings,jfloatArray camera,
        jfloatArray previous,jboolean reset,jclass frame=nullptr,jmethodID ctor=nullptr,double ox=0,double oz=0) {
    jobject view=nullptr;
    withOffline(env,[&](Renderer& r) {
        require(w>0 && h>0 && w<=16384 && h<=16384,"invalid offline resolution");
        float s[40]{};
        const jsize size=settings?env->GetArrayLength(settings):0;
        if (size) env->GetFloatArrayRegion(settings,0,std::min<jsize>(40,size),s);
        require(camera && env->GetArrayLength(camera)>=20,"camera needs at least 20 floats");
        for (float v : s) require(std::isfinite(v),"non-finite offline setting");
        if (size>=38) require(s[36]>=0.f && s[37]>=0.f,"invalid offline budget");
        if (size>=39) require(s[38]==0.f || s[38]==1.f,"invalid adaptive water selection");
        if (size>=40) require(s[39]==0.f || s[39]==1.f,"invalid adaptive canopy selection");
        WeatherExposure exposure;
        if(size>=36) {
            require(s[34]>=0.f && s[34]<=.05f && std::abs(s[35])<=.005f,"invalid weather exposure");
            exposure={s[34],s[35]};
        }
        require(s[14]>=0 && s[14]<=10,"water turbidity must be in [0,10]");
        require(s[18]>=0 && s[18]<=7,"unknown offline integrator");
        OfflineParams o{};
        o.maxDepth=int(s[0]); o.rrDepth=std::max(1,int(s[1])); o.lightSamples=std::max(1,int(s[2]));
        o.bsdfSplits=std::max(1,int(s[3])); o.splitDepth=int(s[4]); o.splitBudget=std::max(0,int(s[5]));
        o.dispersion=s[6]!=0; o.waterDispersion=s[7]!=0; o.volumes=s[8]!=0; o.strict=s[9]!=0;
        o.fogDensity=s[10]; o.fogHeight=s[11]; o.fogFalloff=s[12]; o.fogAnisotropy=s[13];
        o.waterTurbidity=s[14]; o.filterRadius=s[15]; o.clampRadiance=s[16]; o.seed=unsigned(s[17]);
        o.integrator=int(s[18]); o.mergeRadius=s[19]>0?s[19]:.05f; o.mergeAlpha=s[20]>0?s[20]:.75f;
        o.largeStep=s[21]>0?s[21]:.3f; o.manifold=s[22]!=0;
        // Adaptive (7) never uses manifold sampling: its caustic paths belong to the photon estimators (consistent) or to
        // connections / light tracing (unbiased). The refracted-light MIS pair is implemented
        // for the independent PATH / BRANCHED walk only (see docs/transport-validation.md).
        if (o.integrator==7) o.manifold=0;
        o.cameraMedium=unsigned(s[23])|(unsigned(s[24])<<16);
        o.adaptiveMerging=int(s[25]); o.candidate=-1;
        // wavelength splitting at dispersive refractions (offline.cuh bandOnly); SPECTRALGI_WAVE_SPLIT=0: the old collapse
        o.waveSplit=hostOption::integer("SPECTRALGI_WAVE_SPLIT",1);
        o.cameraSplit=o.integrator<=1?hostOption::integer("SPECTRALGI_CAMERA_SPLIT",0):0;
        if(o.cameraSplit>=2) o.waveSplit=2;
        o.windowGuide=o.integrator<=1?std::clamp(hostOption::integer("SPECTRALGI_WINDOW_GUIDE",5),0,9):0;
        o.waterGuide=hostOption::integer("SPECTRALGI_WATER_GUIDE",11);
        o.shoreFootprint=std::clamp(hostOption::integer("SPECTRALGI_SHORE_FOOTPRINT",0),0,2);
        o.adaptiveSunShare=float(std::clamp(hostOption::real("SPECTRALGI_SOLAR_MIS",0.),0.,32.));
        o.volumeConnections=std::clamp(hostOption::integer("SPECTRALGI_VOLUME_CONNECTIONS",0),-64,64);
        o.discProposal=float(std::clamp(hostOption::real("SPECTRALGI_DISC_PROPOSAL",0.),0.,1.));
        o.adaptiveImages=hostOption::integer("SPECTRALGI_ADAPT_IMAGES",0);
        o.dispDiag=hostOption::integer("SPECTRALGI_DISP_DIAG",0);
        o.waveCrn=hostOption::integer("SPECTRALGI_WAVE_CRN",1);
        o.laneCheap=hostOption::integer("SPECTRALGI_LANE_CHEAP",1);
        // Distance sampling in media. 0 disables it, 1 bypasses the sunlit water and mist pilots.
        o.equiangular=hostOption::integer("SPECTRALGI_EQUI",2);
        o.heroStrata=hostOption::integer("SPECTRALGI_HERO_STRATA",0)!=0;
        o.heroControl=std::clamp(hostOption::integer("SPECTRALGI_HERO_CONTROL",0),0,6);
        // camera-chain wavelength reconnection (recon.cuh) in the Adaptive integrator's path-traced tiles, with light
        // paths split at every dispersive refraction; SPECTRALGI_RECONNECT=0 off (tests), higher bits: recon.cuh diagnostics
        const int reconnect=hostOption::integer("SPECTRALGI_RECONNECT",1);
        // (only water seen from air starts it: nothing to reconnect without water dispersion)
        o.reconnect=o.integrator==7 && o.waveSplit==1 && o.waterDispersion ? reconnect : 0;
        if (o.strict) o.maxDepth=0;            // strict: Russian roulette only, never a bounce cap
        weather::Record field{};
        const CameraBlock c=readCamera(env,camera,&field), p=previous?readCamera(env,previous):c;
        o.lens=cameraLens(s+28,c,s[27]);
        o.previousLens=cameraLens(s+28,p,s[33]!=0.f?s[33]:s[27]);
        const bool changed=r.install(readGraphics(env,camera,c),c,field);
        if(frame) {
            // Same ray-query estimator controls as a standalone RayScene. Keep
            // the current and previous cameras, lens and film for motion guides.
            require(nextFrame>std::numeric_limits<jlong>::min(),"ray frame handles exhausted");
            o.integrator=0; o.strict=1; o.maxDepth=0; o.rrDepth=3; o.lightSamples=o.bsdfSplits=1;
            o.clampRadiance=0; o.manifold=o.reconnect=0; o.waterGuide=4;
            r.prepareOffline(w,h,o,c,p,true,false,true,exposure);
            view=env->NewObject(frame,ctor,nextFrame,ox,oz,camera,jint(r.frameMedium()));
            if(view && !env->ExceptionCheck()) activeFrame=nextFrame--;
        } else {
            r.setAdaptiveBudget(size>=38?s[36]:0.f,size>=38?s[37]:0.f,size>=39 && s[38]!=0.f,size>=40 && s[39]!=0.f);
            r.prepareOffline(w,h,o,c,p,changed || reset!=JNI_FALSE,s[26]!=0,false,exposure);
        }
    });
    return view;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineBegin(JNIEnv* env,jclass,jint w,jint h,jfloatArray settings,
                                                                    jfloatArray camera,jfloatArray previous,jboolean reset) {
    beginFrame(env,w,h,settings,camera,previous,reset);
}
JNIEXPORT jobject JNICALL Java_dev_spectralgi_NativeBridge_offlineRayFrame(JNIEnv* env,jclass,jint w,jint h,
        jfloatArray settings,jfloatArray camera,jfloatArray previous,jdouble ox,jdouble oz) {
    jclass frame=env->FindClass("dev/spectralgi/api/RayScene");
    if(!frame) return nullptr;
    jmethodID ctor=env->GetMethodID(frame,"<init>","(JDD[FI)V");
    if(!ctor) return nullptr;
    return beginFrame(env,w,h,settings,camera,previous,JNI_TRUE,frame,ctor,ox,oz);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineWarmAdaptive(JNIEnv* env,jclass,jint warm) {
    withOffline(env,[&](Renderer& r) { r.setAdaptiveWarm(int(warm)); });
}
JNIEXPORT jstring JNICALL Java_dev_spectralgi_NativeBridge_offlineAdaptive(JNIEnv* env,jclass) {
    std::string s;
    withOffline(env,[&](Renderer& r) { s=r.adaptiveSummary(); });
    return env->ExceptionCheck()?nullptr:env->NewStringUTF(s.c_str());
}
JNIEXPORT jboolean JNICALL Java_dev_spectralgi_NativeBridge_offlineCameraAdaptive(JNIEnv* env,jclass) {
    bool camera=false;
    withOffline(env,[&](Renderer& r) { camera=r.cameraAdaptive(); });
    return camera?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jdouble JNICALL Java_dev_spectralgi_NativeBridge_offlineRender(JNIEnv* env,jclass,jint samples,jint x,jint y,jint w,jint h) {
    double ms=0;
    withOffline(env,[&](Renderer& r) { ms=r.renderOffline(samples,x,y,w,h); });
    return ms;
}
JNIEXPORT jdouble JNICALL Java_dev_spectralgi_NativeBridge_offlineDetail(JNIEnv* env,jclass,jint samples,
        jint x,jint y,jint w,jint h,jobject sum,jobject sq) {
    double ms=0;
    withOffline(env,[&](Renderer& r) {
        const size_t bytes=imageBytes(w,h,4);
        require(sum && sq && bytes<=0x7fffffff,"expected two direct RGBA buffers for the crop");
        ms=r.renderDetail(samples,x,y,w,h,pixels(env,sum,bytes),pixels(env,sq,bytes));
    });
    return ms;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineWaterPath(JNIEnv* env,jclass,jint w,jint h,jobject data) {
    withOffline(env,[&](Renderer& r) {
        r.offlineWaterPath(pixels(env,data,imageBytes(w,h,1)),w,h);
    });
}
JNIEXPORT jboolean JNICALL Java_dev_spectralgi_NativeBridge_offlinePrecipitation(JNIEnv* env,jclass,jobject layer) {
    bool active=false;
    withOffline(env,[&](Renderer& r) {
        active=r.offlinePrecipitation(pixels(env,layer,r.filmBytes()));
    });
    return active?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jfloatArray JNICALL Java_dev_spectralgi_NativeBridge_offlineStarGuide(JNIEnv* env,jclass) {
    jfloatArray result=nullptr;
    withOffline(env,[&](Renderer& r) {
        const auto points=r.starGuide();
        if(points.empty()) return;
        result=env->NewFloatArray(jsize(points.size()));
        if(result) env->SetFloatArrayRegion(result,0,jsize(points.size()),points.data());
    },false);
    return result;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineRead(JNIEnv* env,jclass,jobject sum,jobject sumSq,jobject albedo,
                                                                   jobject normal,jobject motion) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return pixels(env,b,r.filmBytes()); };
        r.readOffline(ptr(sum),ptr(sumSq),ptr(albedo),ptr(normal),ptr(motion));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineFilm(JNIEnv* env,jclass,jfloat shiftX,jfloat shiftY,jboolean guides) {
    withOffline(env,[&](Renderer& r) { r.setFilm(shiftX,shiftY,guides!=JNI_FALSE); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineReadSpecular(JNIEnv* env,jclass,jobject out) {
    withOffline(env,[&](Renderer& r) { r.readSpecular(pixels(env,out,r.filmBytes())); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_rrDenoise(JNIEnv* env,jclass,jint w,jint h,jint outW,jint outH,jint quality,
        jobject color,jobject diffuse,jobject specular,jobject normals,jobject depth,jobject motion,jfloat jitterX,jfloat jitterY,
        jfloatArray camera,jfloat frameMs,jfloat preExposure,jboolean reset,jobject output) {
    withOffline(env,[&](Renderer& r) {
        auto rgba=[&](jobject b) { return static_cast<float*>(direct(env,b,imageBytes(w,h,4))); };
        auto* z=static_cast<float*>(direct(env,depth,imageBytes(w,h,1)));
        auto* flow=static_cast<float*>(direct(env,motion,imageBytes(w,h,2)));
        auto* out=static_cast<float*>(direct(env,output,imageBytes(outW,outH,4)));
        r.rrDenoise(w,h,outW,outH,quality,rgba(color),rgba(diffuse),rgba(specular),rgba(normals),z,flow,
                    jitterX,jitterY,readCamera(env,camera),frameMs,preExposure,reset!=JNI_FALSE,out);
    });
}
// The same coordinates as in real time. Only the caller's private staging
// buffers are transformed. The motion / normal planes and source film stay intact.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_filmTransform(JNIEnv* env,jclass,jobject buffer,
        jint stride,jboolean customSensor,jboolean inverse) {
    checkedCall(env,[&] {
        require(stride==3 || stride==4,"invalid film stride");
        float* p=static_cast<float*>(direct(env,buffer,stride*sizeof(float)));
        const size_t bytes=size_t(env->GetDirectBufferCapacity(buffer));
        require(!(bytes%(stride*sizeof(float))) && !(uintptr_t(p)%alignof(float)),"misaligned film data");
        const auto space=customSensor?reconstruction::Space::CustomSensor:reconstruction::Space::StandardObserver;
        for(float* end=p+bytes/sizeof(float);p<end;p+=stride) {
            const V v=inverse?reconstruction::decode(space,read3(p)):reconstruction::encode(space,read3(p));
            p[0]=v.x; p[1]=v.y; p[2]=v.z;
        }
    });
}
static void filterOidn(JNIEnv* env,int w,int h,jobject color,jobject albedo,jobject normal,jobject output,
                       reconstruction::Space space) {
    jniCall(env,[&] {
        auto ptr=[&](jobject b) { return pixels(env,b,imageBytes(w,h,3)); };
        require(ptr(color) && ptr(output),"OIDN needs colour and output buffers");
        oidn.denoise(w,h,ptr(color),ptr(albedo),ptr(normal),ptr(output),space);
    },offlineMutex);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_denoiseOidn(JNIEnv* env,jclass,jint w,jint h,jobject color,
        jobject albedo,jobject normal,jobject output) {
    filterOidn(env,w,h,color,albedo,normal,output,reconstruction::Space::Rgb);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_denoiseSpectralOidn(JNIEnv* env,jclass,jint w,jint h,jobject color,
        jobject albedo,jobject normal,jobject output,jboolean customSensor) {
    filterOidn(env,w,h,color,albedo,normal,output,customSensor?
               reconstruction::Space::CustomSensor:reconstruction::Space::StandardObserver);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_denoiseTemporal(JNIEnv* env,jclass,jint w,jint h,jobject color,jobject albedo,
        jobject normal,jobject motion,jobject previous,jobject output,jboolean first) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return pixels(env,b,imageBytes(w,h,3)); };
        require(ptr(color) && ptr(albedo) && ptr(normal) && ptr(output),"temporal denoiser needs colour, albedo, normal, output");
        r.denoiseTemporal(w,h,ptr(color),ptr(albedo),ptr(normal),pixels(env,motion,imageBytes(w,h,4)),ptr(previous),ptr(output),first!=JNI_FALSE);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_denoiseUpscale(JNIEnv* env,jclass,jint w,jint h,jobject color,jobject albedo,
        jobject normal,jobject motion,jobject output,jboolean first) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return pixels(env,b,imageBytes(w,h,3)); };
        if (!ptr(color) || !ptr(albedo) || !ptr(normal) || !ptr(output)) throw std::runtime_error("upscaling denoiser needs direct colour, albedo, normal, output buffers");
        r.denoiseUpscale(w,h,ptr(color),ptr(albedo),ptr(normal),pixels(env,motion,imageBytes(w,h,4)),pixels(env,output,imageBytes(w,h,12)),first!=JNI_FALSE);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuStart(JNIEnv* env,jclass,jint threads) {
    withOffline(env,[&](Renderer& r) {
        require(threads>=0 && threads<=1024,"invalid CPU worker count");
        r.startCpu(threads);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuStop(JNIEnv* env,jclass) {
    jniCall(env,[]{ offline::cpuStop(); },offlineMutex);
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuPasses(JNIEnv*,jclass) { return offline::cpuPasses(); }
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuNextSeed(JNIEnv*,jclass) { return offline::cpuNextSeed(); }
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuSnapshotPasses(JNIEnv*,jclass) { return offline::cpuSnapshotPasses(); }
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuSchedule(JNIEnv* env,jclass,jint seed,jint limit) {
    jniCall(env,[&] {
        require(seed>=0 && limit>=0 && int64_t(seed)+limit<=0x7fffffff,"invalid offline CPU sample range");
        offline::cpuResumeAt(unsigned(seed),unsigned(limit));
    },offlineMutex);
}
// Standalone clients can still set only the first seed.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuResume(JNIEnv* env,jclass,jint passes) {
    jniCall(env,[&] { offline::cpuResumeAt(unsigned(std::max(0,int(passes)))); },offlineMutex);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineAov(JNIEnv* env,jclass) {
    withOffline(env,[&](Renderer& r) { r.aovPass(true); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineResumeFilm(JNIEnv* env,jclass,jobject sum,jobject sumSq,
        jobject albedo,jobject normal,jobject motion,jint pass,jint iteration) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return pixels(env,b,r.filmBytes()); };
        r.resumeOffline(ptr(sum),ptr(sumSq),ptr(albedo),ptr(normal),ptr(motion),pass,iteration);
    });
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlineIteration(JNIEnv*,jclass) {
    std::lock_guard<std::mutex> guard(offlineMutex);
    return offlineActive?offlineActive->offlineIteration():0;
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlinePasses(JNIEnv*,jclass) {
    std::lock_guard<std::mutex> guard(offlineMutex);
    return offlineActive?offlineActive->offlinePasses():0;
}
JNIEXPORT jintArray JNICALL Java_dev_spectralgi_NativeBridge_offlineOverflow(JNIEnv* env,jclass) {
    unsigned v[4]{};
    withOffline(env,[&](Renderer& r) { r.readOverflow(v); },false);
    if (env->ExceptionCheck()) return nullptr;
    jint out[4]; for(int k=0;k<4;++k) out[k]=jint(v[k]);
    jintArray a=env->NewIntArray(4); if (a) env->SetIntArrayRegion(a,0,4,out);
    return a;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuRead(JNIEnv* env,jclass,jobject sum,jobject sumSq,jobject albedo,jobject normal) {
    jniCall(env,[&] {
        auto ptr=[&](jobject b) { return pixels(env,b,offline::cpuFilmBytes()); };
        offline::cpuRead(ptr(sum),ptr(sumSq),ptr(albedo),ptr(normal));
    },offlineMutex);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineClose(JNIEnv* env,jclass) {
    jniCall(env,[&] {
        offline::cpuClose();
        oidn.close();
        activeFrame=0;
        if (!offlineActive) return;
        CurrentContext current(offlineActive->gpu.context);
        delete std::exchange(offlineActive,nullptr);
    },offlineMutex);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_postModule(JNIEnv* env,jclass,jbyteArray code) {
    withRenderer(env,[&](Renderer& r) {
        require(code!=nullptr,"post PTX is null");
        const jsize n=env->GetArrayLength(code);
        std::string ptx(size_t(n),'\0');
        env->GetByteArrayRegion(code,0,n,reinterpret_cast<jbyte*>(ptx.data()));
        if (!env->ExceptionCheck()) r.loadPost(ptx.c_str());
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_nrcModule(JNIEnv* env,jclass,jbyteArray code) {
    withRenderer(env,[&](Renderer& r) {
        require(code!=nullptr,"NRC PTX is null");
        jsize n=env->GetArrayLength(code);
        std::string ptx(n,'\0');
        env->GetByteArrayRegion(code,0,n,reinterpret_cast<jbyte*>(ptx.data()));
        if (!env->ExceptionCheck()) r.loadNrc(ptx.c_str());
    });
}
JNIEXPORT jboolean JNICALL Java_dev_spectralgi_NativeBridge_dlssActive(JNIEnv*,jclass) {
    std::lock_guard<std::mutex> guard(apiMutex);
    return active && active->dlssActive() ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_origin(JNIEnv* env,jclass,jdouble x,jdouble z) {
    withRenderer(env,[&](Renderer& r) { r.setOrigin(x,z); });
}
JNIEXPORT jstring JNICALL Java_dev_spectralgi_NativeBridge_dlssStatus(JNIEnv* env,jclass) {
    std::lock_guard<std::mutex> guard(apiMutex);
    return env->NewStringUTF(active ? active->dlssStatus().c_str() : "renderer not initialized");
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_releasePbo(JNIEnv* env,jclass,jint pbo) {
    withRenderer(env,[&](Renderer& r) { r.releasePbo(GLuint(pbo)); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_close(JNIEnv* env,jclass) {
    jniCall(env,[&] {
        if (!active) return;
        CurrentContext current(active->gpu.context);
        delete std::exchange(active,nullptr);
    });
}
}
