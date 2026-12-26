#pragma once
// Host-side terrain summary. One sample per column, made once per changed section, independent of
// the game and of camera paths. Water shading never launches an extra visibility ray at a hit.
#include "cascade_grid.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <vector>

namespace weather {
constexpr float empty=-1.e6f;

struct Heights { float roof=empty, water=empty, solid=empty; };
struct SurfaceTile {
    std::array<Heights,256> cells;
    // Headless scenes sometimes use a single large floor/pool instead of block-local quads.
    std::vector<Quad> oversized;
    std::vector<SpillEdge> walls;
    bool active=false,hasWater=false;

    template<class Emit> static void raster(const Quad& q,int x0,int z0,int x1,int z1,Emit emit) {
        for (int tri=0;tri<2;++tri) {
            const auto& a=q.v[0];
            const auto& b=q.v[tri+1];
            const auto& c=q.v[tri+2];
            const float bx=b.x-a.x,bz=b.z-a.z,cx=c.x-a.x,cz=c.z-a.z;
            const float det=bx*cz-bz*cx;
            if (!(std::abs(det)>1.e-7f)) continue;
            const int left=std::max(x0,int(std::floor(std::min({a.x,b.x,c.x}))));
            const int right=std::min(x1,int(std::ceil(std::max({a.x,b.x,c.x}))));
            const int top=std::max(z0,int(std::floor(std::min({a.z,b.z,c.z}))));
            const int bottom=std::min(z1,int(std::ceil(std::max({a.z,b.z,c.z}))));
            for (int z=top;z<bottom;++z) for (int x=left;x<right;++x) {
                const float dx=x+.5f-a.x,dz=z+.5f-a.z;
                const float u=(dx*cz-dz*cx)/det, v=(dz*bx-dx*bz)/det;
                if (u>=-1.e-5f && v>=-1.e-5f && u+v<=1.00001f)
                    emit(x,z,a.y+u*(b.y-a.y)+v*(c.y-a.y),(q.material&255u)==3u);
            }
        }
    }
    void add(const Quad& q) {
        if ((q.material&255u)==3u) hasWater=true;
        // Thin grass and crossed cutouts do not form a roof. Leaves form a shelter.
        if ((q.material&255u)==4u && !(q.material&256u)) return;
        for (const auto& v:q.v) if (v.x<-.001f || v.z<-.001f || v.x>16.001f || v.z>16.001f) {
            oversized.push_back(q);
            return;
        }
        SpillEdge::collect(q,walls);
        raster(q,0,0,16,16,[&](int x,int z,float y,bool water) {
            auto& c=cells[z*16+x];
            c.roof=std::max(c.roof,y);
            if (water) c.water=std::max(c.water,y);
            else c.solid=std::max(c.solid,y);
            active=true;
        });
    }
};

struct SurfaceAtlas {
    int x=0,z=0,side=0;
    std::vector<SurfaceColumn> data;
    Cascades falls;
    SurfaceGrid::Levels levels=SurfaceGrid::Mixed;
    float pool=empty;

    void begin(int left,int top,int size) {
        side=size; x=left; z=top;
        falls.clear();
        levels=SurfaceGrid::Mixed;
        pool=empty;
        data.assign(size_t(side)*side,{empty,empty,0.f,empty});
    }
    void merge(int sx,int sy,int sz,const SurfaceTile& tile) {
        const int ox=sx*16-x, oz=sz*16-z;
        const float y=float(sy*16);
        falls.merge(ox,sy*16,oz,side,tile.walls);
        if (tile.active && ox<side && oz<side && ox+16>0 && oz+16>0) {
            for (int j=std::max(0,-oz);j<std::min(16,side-oz);++j)
                for (int i=std::max(0,-ox);i<std::min(16,side-ox);++i) {
                    const auto& a=tile.cells[j*16+i];
                    auto& b=data[(oz+j)*side+ox+i];
                    if (a.roof!=empty) b.roof=std::max(b.roof,y+a.roof);
                    if (a.water!=empty) b.water=std::max(b.water,y+a.water);
                    if (a.solid!=empty) b.solid=std::max(b.solid,y+a.solid);
                }
        }
        for (const Quad& q:tile.oversized)
            SurfaceTile::raster(q,-ox,-oz,side-ox,side-oz,[&](int i,int j,float height,bool water) {
                auto& c=data[(oz+j)*side+ox+i];
                c.roof=std::max(c.roof,y+height);
                if (water) c.water=std::max(c.water,y+height);
                else c.solid=std::max(c.solid,y+height);
            });
    }

    // Two passes of a distance transform at block resolution. A dam, a step or a roof limits fetch.
    void finish() {
        auto distance=[](const SurfaceColumn& a,const SurfaceColumn& b) {
            return std::abs(a.water-b.water)<.65f ? b.fetch+1.f : 1.f;
        };
        for (int j=0;j<side;++j) for (int i=0;i<side;++i) {
            auto& c=data[j*side+i];
            if (c.water==empty || c.roof>c.water+.075f) continue;
            c.fetch=10.f;
            if (i) c.fetch=std::min(c.fetch,distance(c,data[j*side+i-1]));
            if (j) c.fetch=std::min(c.fetch,distance(c,data[(j-1)*side+i]));
        }
        for (int j=side-1;j>=0;--j) for (int i=side-1;i>=0;--i) {
            auto& c=data[j*side+i];
            if (c.fetch==0.f) continue;
            if (i<side-1) c.fetch=std::min(c.fetch,distance(c,data[j*side+i+1]));
            if (j<side-1) c.fetch=std::min(c.fetch,distance(c,data[(j+1)*side+i]));
        }
        // A lake can start many dry blocks away from a receiver. Keep
        // the majority elevation, if any, by cancelling unlike pairs.
        // The proposal always checks the projected cell, even if the
        // candidate was arbitrary on a map with no majority.
        int votes=0;
        levels=SurfaceGrid::Dry;
        for (auto& c:data) {
            c.fetch*=.1f;
            if(c.water==empty) continue;
            if(levels==SurfaceGrid::Dry) levels=SurfaceGrid::Flat;
            else if(c.water!=pool) levels=SurfaceGrid::Mixed;
            if(votes==0) pool=c.water;
            votes+=c.water==pool?1:-1;
        }
        falls.build(side,data);
    }
    SurfaceGrid view(double originX,double originZ,const SurfaceColumn* columns) const {
        return {columns,side,side,float(x-originX),float(z-originZ),levels,pool,nullptr};
    }
};
} // namespace weather
