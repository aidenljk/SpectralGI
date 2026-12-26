#pragma once
#include "runtime_library.h"
#include "live/reconstruction.cuh"
#include <algorithm>
#include <vector>

namespace sgi {

// Display reconstruction of signed film channels. The filter's ordinary
// positive RGB mode works well in gamut, but cannot return a negative
// red for a saturated cyan spectral response. Use both estimates on
// mixed images. Select between them with a *scalar* weight so that
// coverage of a saturated detail never differs by colour channel.
struct FilmGamut {
    static constexpr float transition=.04f;
    std::vector<float> weight;

    // Two separable box passes approximate a sigma = sqrt(8) footprint.
    // A single negative sample on a noisy edge should not switch an
    // entire frame or make an abrupt seam across a denoising footprint.
    static void scan(const float* src,float* dst,int length,int stride) {
        constexpr int r=3;
        auto sample=[&](int x) { return src[std::clamp(x,0,length-1)*stride]; };
        double sum=0;
        for(int x=-r;x<=r;++x) sum+=sample(x);
        for(int x=0;x<length;++x) {
            dst[x*stride]=float(sum/(2*r+1));
            sum+=double(sample(x+r+1))-sample(x-r);
        }
    }
    bool mixed(int w,int h,const float* color) {
        weight.resize(size_t(w)*h);
        for(size_t i=0;i<weight.size();++i) {
            const V c=read3(color+3*i);
            const float loss=std::max(0.f,-c.x)+std::max(0.f,-c.y)+std::max(0.f,-c.z);
            const float pos=std::max(0.f,c.x)+std::max(0.f,c.y)+std::max(0.f,c.z);
            weight[i]=std::min(1.f,loss/std::max(1e-20f,pos));
        }
        std::vector<float> tmp(weight.size());
        for(int pass=0;pass<2;pass++) {
            for(int y=0;y<h;++y) scan(weight.data()+y*w,tmp.data()+y*w,w,1);
            for(int x=0;x<w;++x) scan(tmp.data()+x,weight.data()+x,h,w);
        }
        return *std::min_element(weight.begin(),weight.end())<transition;
    }

    // Also keep a narrow, genuinely out-of-gamut source even if only a
    // single reconstructed pixel sees it. A noisy input alone is weaker
    // evidence, since neighbouring packets may cover the missing band.
    float amount(size_t i,V estimate) const {
        const float below=maximum(-estimate)/std::max(1e-20f,maximum(estimate));
        return smooth01(std::max(weight[i],below)/transition);
    }
};

// ---- Intel Open Image Denoise (photo mode), loaded at run time from the extracted natives directory.
struct Oidn {
    HMODULE dll{};
    void* (*newDevice)(int){}; void (*commitDevice)(void*){}; void* (*newBuffer)(void*,size_t){};
    void (*writeBuffer)(void*,size_t,size_t,const void*){}; void (*readBuffer)(void*,size_t,size_t,void*){};
    void* (*newFilter)(void*,const char*){};
    void (*setFilterImage)(void*,const char*,void*,int,size_t,size_t,size_t,size_t,size_t){};
    void (*setFilterBool)(void*,const char*,bool){}; void (*commitFilter)(void*){}; void (*executeFilter)(void*){};
    int (*getDeviceError)(void*,const char**){};
    void (*releaseBuffer)(void*){}; void (*releaseFilter)(void*){}; void (*releaseDevice)(void*){};
    void* device{};
    void loadSymbols() {
        if (dll) return;
        LibraryLoad get("OpenImageDenoise.dll");
        get(newDevice,"oidnNewDevice"); get(commitDevice,"oidnCommitDevice"); get(newBuffer,"oidnNewBuffer");
        get(writeBuffer,"oidnWriteBuffer"); get(readBuffer,"oidnReadBuffer"); get(newFilter,"oidnNewFilter");
        get(setFilterImage,"oidnSetFilterImage"); get(setFilterBool,"oidnSetFilterBool"); get(commitFilter,"oidnCommitFilter");
        get(executeFilter,"oidnExecuteFilter"); get(getDeviceError,"oidnGetDeviceError");
        get(releaseBuffer,"oidnReleaseBuffer"); get(releaseFilter,"oidnReleaseFilter"); get(releaseDevice,"oidnReleaseDevice");
        dll=get.commit();
    }
    void load() {
        if (device) return;
        loadSymbols();
        NativeRef next(newDevice(0),releaseDevice); // default: CUDA if available, else CPU
        require(bool(next),"OIDN device creation failed");
        commitDevice(next.get());
        const char* message=nullptr;
        if (getDeviceError(next.get(),&message)) throw std::runtime_error(std::string("OIDN: ")+(message?message:"commit failed"));
        device=next.release();
    }
    void close() {
        if (device) releaseDevice(std::exchange(device,nullptr));
    }
    void check() {
        const char* message=nullptr;
        if (getDeviceError(device,&message)) throw std::runtime_error(std::string("OIDN: ")+(message?message:"error"));
    }
    // color/albedo/normal/output: float RGB (3 floats per pixel); albedo/normal may be null.
    void denoise(int w,int h,const float* color,const float* albedo,const float* normal,float* output,
                 reconstruction::Space space=reconstruction::Space::Rgb) {
        load();
        const size_t bytes=size_t(w)*h*3*sizeof(float);
        auto allocate=[&]() {
            NativeRef p(newBuffer(device,bytes),releaseBuffer);
            check();
            require(bool(p),"OIDN buffer allocation failed");
            return p;
        };
        auto makeFilter=[&]() {
            NativeRef f(newFilter(device,"RT"),releaseFilter);
            check();
            require(bool(f),"OIDN filter creation failed");
            return f;
        };
        auto run=[&](void* filter) {
            check();
            commitFilter(filter); check();
            executeFilter(filter); check();
        };
        auto bind=[&](void* filter,const char* name,void* buffer) {
            setFilterImage(filter,name,buffer,3,size_t(w),size_t(h),0,0,0);
        };
        auto bc=allocate(),bo=allocate();
        NativeRef ba(nullptr,releaseBuffer),bn(nullptr,releaseBuffer);
        if (albedo) ba=allocate();
        if (albedo && normal) bn=allocate();

        using reconstruction::Space;
        const size_t count=size_t(w)*h;
        // An entirely in-gamut frame takes exactly the usual single pass.
        if (space!=Space::Rgb && std::none_of(color,color+3*count,[](float v){ return v<0.f; }))
            space=Space::Rgb;
        FilmGamut gamut;
        const bool blend=space==Space::StandardObserver && gamut.mixed(w,h,color);
        // One host staging plane, recycled first for the encoded inputs
        // and then for the signed result. Neither input is changed.
        std::unique_ptr<float[]> work;
        if (space!=Space::Rgb) work.reset(new float[3*count]);
        auto store=[](float* d,V v){ d[0]=v.x; d[1]=v.y; d[2]=v.z; };
        auto stage=[&](void* dst,const float* input,Space mode) {
            if (mode!=Space::Rgb) {
                for(size_t i=0;i<count;++i)
                    store(work.get()+3*i,reconstruction::encode(mode,read3(input+3*i)));
                input=work.get();
            }
            writeBuffer(dst,0,bytes,input);
            check();
        };
        // Prefilter the guides before declaring them clean. Only the
        // albedo changes basis. The filtered normal is shared by both runs.
        auto prefilter=[&](const char* name,void* target) {
            auto f=makeFilter();
            bind(f.get(),name,target); bind(f.get(),"output",target);
            run(f.get());
        };
        if (bn) {
            stage(bn.get(),normal,Space::Rgb);
            prefilter("normal",bn.get());
        }
        auto filter=makeFilter();
        bind(filter.get(),"color",bc.get());
        if (ba) bind(filter.get(),"albedo",ba.get());
        if (bn) bind(filter.get(),"normal",bn.get());
        bind(filter.get(),"output",bo.get());
        setFilterBool(filter.get(),"hdr",true);
        if (ba) setFilterBool(filter.get(),"cleanAux",true);
        auto reconstruct=[&](Space mode,float* dest) {
            stage(bc.get(),color,mode);
            if (ba) {
                stage(ba.get(),albedo,mode);
                prefilter("albedo",ba.get());
            }
            run(filter.get());
            readBuffer(bo.get(),0,bytes,dest); check();
        };
        if (space==Space::Rgb) {
            reconstruct(space,output);
            return;
        }
        reconstruct(space,work.get());
        if (blend) reconstruct(Space::Rgb,output);
        for(size_t i=0;i<count;++i) {
            V c=reconstruction::decode(space,read3(work.get()+3*i));
            if (blend) c=mix3(read3(output+3*i),c,gamut.amount(i,c));
            store(output+3*i,c);
        }
    }
};
} // namespace sgi
