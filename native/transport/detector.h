#pragma once
#include "../optics.cuh"

// Scrambled Sobol points for the independent path tracer. Keep the camera
// projection, wavelength, pupil and early path decisions on fixed axes.
// Deeper events continue on a separate pseudorandom stream. The Java
// SampleSequence implementation shares these directions and permutation.
namespace detector {
SG unsigned reverse(unsigned v) {
#if defined(__CUDA_ARCH__) || defined(__CUDACC_RTC__)
    return __brev(v);
#else
    v=((v&0x55555555u)<<1)|((v>>1)&0x55555555u);
    v=((v&0x33333333u)<<2)|((v>>2)&0x33333333u);
    v=((v&0x0f0f0f0fu)<<4)|((v>>4)&0x0f0f0f0fu);
    return (v>>24)|((v>>8)&0xff00u)|((v<<8)&0xff0000u)|(v<<24);
#endif
}

// Degree, interior coefficients (x^1 in bit 0), initial odd numerators.
// Store the most significant digit of each direction in bit zero so a
// prefix of any length stays a prefix during the integer scramble.
struct Polynomial {
    unsigned degree, interior, m[5];
};
template<int D,int K> SG constexpr unsigned direction() {
    static_assert(D>=2 && D<=10 && K>=0 && K<16);
    constexpr Polynomial polys[]={
        {2, 1,{1,1}},
        {3, 1,{1,3,1}},
        {3, 2,{1,1,5}},
        {4, 1,{1,3,5,7}},
        {4, 4,{1,1,3,11}},
        {5, 2,{1,1,1,15,23}},
        {5, 4,{1,3,5,1,31}},
        {5, 7,{1,3,7,3,25}},
        {5,11,{1,1,5,15,19}}
    };
    constexpr auto p=polys[D-2];
    constexpr unsigned s=p.degree;
    unsigned c[K+1]{};
    for(unsigned k=0;k<=K;++k) {
        if(k<s) {
            for(unsigned i=0;i<=k;++i) c[k]=(c[k]<<1)|((p.m[k]>>i)&1u);
        } else {
            c[k]=c[k-s]^(c[k-s]<<s);
            for(unsigned i=1;i<s;++i)
                if((p.interior>>(i-1))&1u) c[k]^=c[k-s+i];
        }
    }
    return c[K];
}
template<int D,int K=15> SG unsigned apply(unsigned i) {
    constexpr unsigned column=direction<D,K>();
    const unsigned v=i&(1u<<K)?column:0u;
    if constexpr(K==0) return v;
    else return v^apply<D,K-1>(i);
}
template<int D> SG unsigned digits(unsigned i) {
    if constexpr(D==0) return i;
    else if constexpr(D==1) {
        // Pascal matrix modulo two, for the second filter variate.
        i^=(i>>1)&0x5555;
        i^=(i>>2)&0x3333;
        i^=(i>>4)&0x0f0f;
        return i^(i>>8);
    }
    else return apply<D>(i);
}

// Every output digit depends only on the input prefix. With fixed
// key, the multiplier of x is odd. With fixed x the coefficient of
// the key is 2*x+1, also odd. Both maps permute 32-bit words.
SG unsigned scramble(unsigned x,unsigned key) {
    x=x*(2u*key+1u)+key;
    x^=x*0x68bc21eau;
    x*=0x967a889bu;
    x^=x*0x9e3779bau;
    return reverse(x);
}

// A new key after 2^16 points avoids repeating the finite net. Neither
// tile layout nor samples-per-launch participates in either seed.
SG unsigned pathSeed(unsigned pixel,unsigned seed,unsigned pass,bool lens) {
    unsigned state=hash32(pixel*0x9e3779b9u^hash32(seed*0x85ebca6bu+pass));
    // Reserve the camera draws in the original stream. A sampler change
    // need not also reshuffle every independent free flight and shadow.
    randomWord(state); randomWord(state); randomWord(state);
    if(lens) { randomWord(state); randomWord(state); }
    return state;
}

enum Axis {
    FilmX,FilmY,Wavelength,PupilU,PupilV,Light,Component,BsdfU,BsdfV,InterfaceA,InterfaceB
};

struct Sampler {
    unsigned i,key;
    int cameraAxis=0;
    Sampler(unsigned pixel,unsigned seed,unsigned pass)
        :i(pass&65535u),key(hash32(pixel*0x632be5abu^hash32(seed*0x85ebca6bu+(pass>>16)))) {}

    template<int D> float get() const {
        const unsigned salt=hash32(key+0x9e3779b9u*(D+1));
        return float(scramble(digits<D>(i),salt)>>8)*(1.f/16777216.f);
    }
    // Filter first, then the two pupil coordinates. Reserve dimension 2
    // for wavelength selection whether the aperture is open or closed.
    float next() {
        switch(cameraAxis++) {
            case 0: return get<FilmX>();
            case 1: return get<FilmY>();
            case 2: return get<PupilU>();
            default: return get<PupilV>();
        }
    }
};
} // namespace detector
