#pragma once
#include <algorithm>
#include <array>
#include <cstddef>
#include <vector>
#include <stdexcept>
#include "shared.h"

// One ordered device list, partitioned by kernel and then by descending
// sample count. A launch for sample j covers a prefix of the group. The
// stable order within each count is the original scan order of the tiles.
struct AdaptiveDispatch {
    using Bytes=std::vector<unsigned char>;
    using Counts=std::array<unsigned,ADAPT_MAX_K>;
    std::vector<unsigned> ordered;
    std::array<Counts,2> launches{};
    size_t ptTiles=0,bdTiles=0,reconTiles=0;
    double ptPixels=0,bdPixels=0,ptSamples=0,reconSamples=0;

    // A camera net and its learned proposal are a pair. The members of
    // a scrambled net are correlated. Updating the proposal halfway
    // through would let earlier points steer later points of that net.
    // Freeze it for [0,1), [1,2), [2,4), ... and rescramble on each
    // publication. A resumed film retrains from its absolute next pass.
    struct CameraBlock {
        unsigned id;
        bool train,publish;
    };
    static CameraBlock cameraBlock(unsigned start,unsigned local) {
        constexpr unsigned limit=256;
        unsigned first=0;
        for(unsigned j=1;j<=limit && j<=local;j<<=1) first=j;
        const bool train=local<limit;
        return {start+first+1u,train,train && (local&(local+1u))==0};
    }

    // A single 3x3 dilation in tile coordinates. Keep diagonal neighbours
    // and clip before flattening. Never feed this pass back into itself.
    static int dilate(Bytes& mask,int stride) {
        if(stride<=0 || mask.size()%size_t(stride))
            throw std::logic_error("Invalid reconnection tile grid");
        const Bytes previous=mask;
        const int rows=int(mask.size()/size_t(stride));
        for(int y=0;y<rows;++y) for(int x=0;x<stride;++x) {
            if(!previous[y*stride+x]) continue;
            for(int j=std::max(0,y-1);j<=std::min(rows-1,y+1);++j)
                for(int i=std::max(0,x-1);i<=std::min(stride-1,x+1);++i)
                    mask[j*stride+i]=1;
        }
        return int(std::count_if(mask.begin(),mask.end(),[](unsigned char b){ return b!=0; }));
    }

    int pixels(unsigned tile) const {
        const int tx=int(tile)%columns, ty=int(tile)/columns;
        return std::min(16,width-16*tx)*std::min(16,height-16*ty);
    }

    // reconMask==nullptr means a single kernel for all path-traced tiles.
    // The caller commits only after every changed device buffer is uploaded.
    bool prepare(int w,int h,const Bytes& mode,const Bytes& k,bool recon,const Bytes* reconMask) {
        if(!recon) reconMask=nullptr;
        if(valid && width==w && height==h && useRecon==recon && masked==(reconMask!=nullptr) &&
           (!masked || lastMask==*reconMask) && lastMode==mode && lastK==k) return false;
        valid=false;
        if(w<=0 || h<=0 || mode.size()!=k.size() || (reconMask && reconMask->size()!=mode.size()) ||
           mode.size()!=(size_t(w)+15)/16*((size_t(h)+15)/16))
            throw std::logic_error("Invalid adaptive tile grid");
        width=w; height=h; columns=int((size_t(w)+15)/16);
        useRecon=recon; masked=reconMask!=nullptr;
        lastMode=mode; lastK=k;
        if(masked) lastMask=*reconMask;
        launches={};
        ptPixels=bdPixels=ptSamples=reconSamples=0;
        bdTiles=0;
        auto group=[&](size_t i) { return recon && (!reconMask || (*reconMask)[i]) ? 0 : 1; };
        for(size_t i=0;i<mode.size();++i) {
            if(mode[i]>2 || k[i]==0 || k[i]>ADAPT_MAX_K)
                throw std::logic_error("Invalid adaptive sample count or estimator");
            if(mode[i]==0) {
                const int g=group(i), n=pixels(unsigned(i));
                ++launches[g][k[i]-1];
                ptPixels+=n;
                ptSamples+=n*k[i];
                if(!g) reconSamples+=n*k[i];
            } else if(mode[i]==1) {
                ++bdTiles;
                bdPixels+=pixels(unsigned(i));
            }
        }
        std::array<Counts,2> next;
        unsigned total=0;
        for(int g=0;g<2;g++) {
            unsigned prefix=0;
            for(int j=ADAPT_MAX_K-1;j>=0;--j) {
                next[g][j]=total;
                total+=launches[g][j];
                prefix+=launches[g][j];
                launches[g][j]=prefix;
            }
        }
        ptTiles=total;
        reconTiles=launches[0][0];
        ordered.resize(ptTiles+bdTiles);
        for(size_t i=0;i<mode.size();++i) {
            if(mode[i]==0) ordered[next[group(i)][k[i]-1]++]=unsigned(i);
            else if(mode[i]==1) ordered[total++]=unsigned(i);
        }
        return true;
    }

    void commit() { valid=true; }

private:
    bool valid=false,useRecon=false,masked=false;
    int width=0,height=0,columns=0;
    Bytes lastMode,lastK,lastMask;
};
