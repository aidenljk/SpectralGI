#pragma once
#include "lamp_image.h"
#include "lamp_depth.h"

// For a distant source the point sample at the pixel centre can miss
// the luminous area in most frames. Integrate the direct camera image
// over the source instead. The filters are normalized in raster space, so
// an unoccluded image crossing a pixel border keeps its total flux.
// Lighting at other vertices and reflected/refracted images still use
// the unmodified radiance and MIS densities.
namespace lampImage {
SG float share(const Emitter& e) {
    if(!(e.info.w>0.f) || !(e.corner.w>0.f) || __float_as_uint(e.ident.z)) return 0.f;
    const V u=color3(e.edgeU),v=color3(e.edgeV),t=color3(e.diag);
    const V p=color3(e.corner)-cameraOrigin();
    const float z=dot3(p+(u+v+t)*.25f,read3(params.camera+3));
    if(z<1.f || (dot3(cross3(u,t),p)>=0.f && dot3(cross3(t,v),p)>=0.f)) return 0.f;
    // The two triangles can have different slopes, areas and orientation.
    // Make a single handoff decision for both, using all four edges.
    float extent=fmaxf(fmaxf(dot3(u,u),dot3(v,v)),fmaxf(dot3(t-u,t-u),dot3(t-v,t-v)));
    if(e.uv2.w==wick::cameraOnly) {
        // Only the camera restricts these rotated 16x16 sides. Test
        // visibility against their actual triangles, including the seam.
        if(!stockTorch(unsigned(e.info.y),e.info.x) ||
           !torchHead(params.sections[__float_as_uint(e.ident.x)][__float_as_uint(e.ident.y)]).side)
            return 0.f;
        extent*=1.f/64.f;
    } else if((unsigned(e.info.y)&lamp::Cutout) && e.uv2.z!=1.f &&
       (fmaxf(fmaxf(fabsf(e.uv.x),fabsf(e.uv.z)),fabsf(e.uv2.x))*params.atlasWidth>4.01f ||
        fmaxf(fmaxf(fabsf(e.uv.y),fabsf(e.uv.w)),fabsf(e.uv2.y))*params.atlasUvHeight>4.01f)) return 0.f;
    const float pixels=.5f*sqrtf(extent)*fmaxf(float(params.height),params.width/params.camera[13])/
                       (params.camera[12]*z);
    return 1.f-smooth01((pixels-1.4f)*.625f);
}
SG float remaining(unsigned instance,unsigned face) {
    const int i=emitterIndexOf(instance,face);
    return i<0?1.f:1.f-share(params.emitters[i]);
}
SG void add(int x,int y,float w,V energy) {
    if(w<=0.f) return;
    const auto layer=params.lamps;
    if(layer.cells) {
        if(unsigned(x)>=unsigned(params.outWidth) || unsigned(y)>=unsigned(params.outHeight)) return;
        const unsigned key=unsigned(x+y*params.outWidth)+1u;
        unsigned i=hash32(key)&layer.mask;
        // At least one third of the table stays empty, even with zero
        // overlap. No cell is deleted or reassigned within a frame.
        for(;;i=(i+1)&layer.mask) {
            auto& pixel=layer.cells[i];
            const unsigned owner=atomicCAS(&pixel.address,0u,key);
            if(owner && owner!=key) continue;
            atomicAdd(&pixel.r,energy.x*w);
            atomicAdd(&pixel.g,energy.y*w);
            atomicAdd(&pixel.b,energy.z*w);
            return;
        }
    }
    if(unsigned(x)>=unsigned(params.width) || unsigned(y)>=unsigned(params.height)) return;
    F4* out=params.accum+y*params.width+x;
    atomicAdd(&out->x,energy.x*w);
    atomicAdd(&out->y,energy.y*w);
    atomicAdd(&out->z,energy.z*w);
}
// GL sees the torch even when every low-resolution jitter ray in a
// 3 by 3 footprint missed it. Recover exactly that centre sample only
// where the separate small-light filter contributed. A key has one
// owner, so hits from overlapping light footprints cannot race.
SG void resolveDepth(unsigned i) {
    const auto cell=params.lamps.cells[i];
    if(!cell.address || !(cell.r>0.f || cell.g>0.f || cell.b>0.f)) return;
    const unsigned at=cell.address-1;
    if((params.output[at]>>24)!=255u) return;
    const int w=params.outWidth,h=params.outHeight;
    const float* c=params.camera;
    const V d=rayDirectionSized(c,float(at%w)+.5f,float(at/w)+.5f,w,h);
    const float radius=c[C_RADIUS]>0.f?c[C_RADIUS]:FAR_RAY;
    const Hit hit=trace(cameraOrigin(),d,primaryLimit(d,radius),OPTIX_RAY_FLAG_NONE,VIS_PRIMARY|VIS_LOOK);
    if(!(hit.t>0.f)) return;
    const float z=hit.t*dot3(d,read3(c+3));
    float& depth=params.outputDepth[at];
    depth=torchDepth(materialOf(hit),z,depth);
}
} // namespace lampImage

extern "C" __global__ void __raygen__lampImage() {
    using namespace lampImage;
    const uint3 index=optixGetLaunchIndex();
    const auto size=optixGetLaunchDimensions();
    if(size.y==depthRows) {
        resolveDepth(index.x+size.x*index.y);
        return;
    }
    const unsigned id=index.x;
    const Emitter& e=params.emitters[id/samples];
    const float portion=share(e);
    if(portion<=0.f) return;
    // One point per 4x4 stratum, one per 1/16 strip on either axis,
    // exactly eight in each triangle. The packed permutations avoid
    // diagonal ties and fit the first two moments of the triangles.
    const unsigned shift=(id%samples)*4;
    float a=(float((0xc950da73eb62f841ull>>shift)&15)+.5f)/samples;
    float b=(float((0xfdceb89a75461203ull>>shift)&15)+.5f)/samples;
    wick::Head head{};
    float coverage=0.f;
    if(stockTorch(unsigned(e.info.y),e.info.x)) {
        static_assert(samples==16);
        head=torchHead(params.sections[__float_as_uint(e.ident.x)][__float_as_uint(e.ident.y)]);
        const int rows=params.atlasUvHeight>0?params.atlasUvHeight:params.atlasHeight;
        coverage=wick::project(head,e,params.atlasWidth,rows,id%samples,a,b);
    }
    const EmitterCoord coord=a>b?EmitterCoord{a-b,b,0u}:EmitterCoord{a,b-a,1u};
    const V eye=cameraOrigin();
    const V u=coord.triangle?color3(e.diag):color3(e.edgeU);
    const V v=coord.triangle?color3(e.edgeV):color3(e.diag);
    const V p=(color3(e.corner)-eye)+u*coord.a+v*coord.b;
    const float projected=-dot3(cross3(u,v),p);
    if(projected<=0.f) return;
    const float* c=params.camera;
    const float z=dot3(p,read3(c+3));
    if(z<=.001f) return;
    const bool display=params.lamps.cells!=nullptr;
    const int width=display?params.outWidth:params.width,height=display?params.outHeight:params.height;
    const bool jitter=params.dlssOn && !display;
    const float fx=.5f*width/(c[12]*c[13]),fy=.5f*height/c[12];
    const float sx=.5f*width+fx*dot3(p,read3(c+6))/z-(jitter?params.jitter[0]:.5f);
    const float sy=.5f*height+fy*dot3(p,read3(c+9))/z-(jitter?params.jitter[1]:.5f);
    const float margin=display?2.f:1.f;
    if(sx<=-margin || sx>=width-1+margin || sy<=-margin || sy>=height-1+margin) return;
    const float dist=sqrtf(dot3(p,p));
    const V d=p*(1.f/dist);
    const float radius=c[C_RADIUS]>0.f?c[C_RADIUS]:FAR_RAY;
    // A sample is visible only if this exact face is the first hit.
    // This includes cutouts, other emitters and intervening windows.
    const Hit h=trace(eye,d,fminf(dist+.1f,primaryLimit(d,radius)),OPTIX_RAY_FLAG_NONE,VIS_PRIMARY|VIS_LOOK);
    if(h.t<0.f || h.instance!=__float_as_uint(e.ident.x) || (h.primitive>>1)!=__float_as_uint(e.ident.y)) return;
    // A fold can occlude the other half of its own face. Cropped
    // rectangles are planar and their diagonal need not be the mesh seam.
    if(e.uv2.z!=1.f && (h.primitive&1u)!=coord.triangle) return;
    const V L=coverage>0.f?torchColor(head,id&3u,e.info.x*coverage):emitterRadiance(e,coord);
    if(!(maximum(L)>0.f)) return;
    // dA to raster area. The cross product gives twice this triangle's
    // area and exactly half the samples integrate it.
    const float area=fx*fy*projected/(z*z*z);
    V energy=L*liveFog::shadow(0u,eye,d,dist,true)*(area*portion/samples);
    if(display) {
        // The low-resolution finish pass still owns all in-scattering.
        // Apply only the transmittance to this separated term, using
        // the actual visibility distance, even over a sky pixel.
        const float veil=atmosphericLook()?lookVeil(dist):0.f;
        const float fade=params.fog.invRange>0.f?terrainFade(d,dist):
                         (landscape::captured()?landscape::fade(d,dist):0.f);
        float pathT=1.f;
        if((params.sky.cloud || params.sky.rain.table || atmosphere::luminousStroke()) &&
           atmosphere::intersects(d,dist)) pathT=atmosphere::segment(d,dist).w;
        if(c[C_FOG]<=0.f && atmosphere::localAir())
            energy=energy*atmosphere::aerialRgb(d,dist,pathT).through;
        energy=energy*((1.f-fade)*(1.f-veil)*pathT);
        // Integrate in linear light. Keeping the tails at a half-pixel
        // crossing reduces pulsation after the nonlinear display curve.
        const int x=int(floorf(sx)),y=int(floorf(sy));
        const auto k=lampImage::footprint(sx-x,sy-y);
        add(x,y-1,k.topLeft,energy); add(x+1,y-1,k.topRight,energy);
        add(x-1,y,k.upper.outsideLeft,energy); add(x,y,k.upper.left,energy);
        add(x+1,y,k.upper.right,energy); add(x+2,y,k.upper.outsideRight,energy);
        add(x-1,y+1,k.lower.outsideLeft,energy); add(x,y+1,k.lower.left,energy);
        add(x+1,y+1,k.lower.right,energy); add(x+2,y+1,k.lower.outsideRight,energy);
        add(x,y+2,k.bottomLeft,energy); add(x+1,y+2,k.bottomRight,energy);
        return;
    }
    const int x=int(floorf(sx)),y=int(floorf(sy));
    const float s=sx-x,t=sy-y;
    add(x,y,(1.f-s)*(1.f-t),energy);
    add(x+1,y,s*(1.f-t),energy);
    add(x,y+1,(1.f-s)*t,energy);
    add(x+1,y+1,s*t,energy);
}
