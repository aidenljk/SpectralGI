#pragma once
// Matching layout in api/PrecipitationField.java. The optional grid
// is kept outside the fixed launch block and expanded once for CPU
// and GPU interpolation.
namespace climate {
constexpr int Side=16, Count=Side*Side*Side;
constexpr int Words=(Count+11)/12, Floats=6+Words;
constexpr unsigned Dry=0, Rain=1, Snow=2;

#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_CLIMATE __device__ __forceinline__
#else
#define SG_CLIMATE inline
#endif

struct Field {
    float x,y,z,invSpacing;
    unsigned phases;
    unsigned char types[Count];

#ifndef __CUDACC_RTC__
    bool decode(const float* c) {
        if(c[0]!=-73913.f || c[1]!=1.f) return false;
        for(int i=2;i<5;i++) if(!(c[i]>=-1.e8f && c[i]<=1.e8f)) return false;
        if(!(c[5]>=.25f && c[5]<=256.f)) return false;
        x=c[2]; y=c[3]; z=c[4]; invSpacing=1.f/c[5];
        phases=0;
        for(int i=0;i<Words;++i) {
            const float v=c[6+i];
            if(!(v>=0.f && v<=(i==Words-1?255.f:16777215.f))) return false;
            unsigned bits=unsigned(v);
            if(float(bits)!=v || (bits&(bits>>1)&0x555555u)) return false;
            for(int j=0;j<12 && 12*i+j<Count;++j,bits>>=2) {
                types[12*i+j]=static_cast<unsigned char>(bits&3u);
                phases|=bits&3u;
            }
        }
        return true;
    }
#endif
    struct Axis { int i; float offset; };
    SG_CLIMATE Axis axis(float delta) const {
        const float t=delta*invSpacing;
        if(!(t>0.f)) return {0,0.f};
        if(t>=Side-1) return {Side-2,1.f};
        return {int(t),t-int(t)};
    }

    // Integer coordinates are sample centres. Interpolate the one-hot
    // type probabilities, so drizzle can mix with snow at the snow line.
    SG_CLIMATE float weight(unsigned phase,float px,float py,float pz) const {
        if(phase && !(phases&phase)) return 0.f;
        const Axis a=axis(px-x),b=axis(py-y),c=axis(pz-z);
        const int first=a.i+Side*(c.i+Side*b.i);
        auto lerp=[](float u,float v,float t){return u+(v-u)*t;};
        auto row=[&](int i) {
            return lerp(float(types[i]==phase),float(types[i+1]==phase),a.offset);
        };
        auto plane=[&](int i){return lerp(row(i),row(i+Side),c.offset);};
        return lerp(plane(first),plane(first+Side*Side),b.offset);
    }
};
#undef SG_CLIMATE
} // namespace climate
