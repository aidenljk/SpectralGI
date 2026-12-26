#pragma once
#include "raster.h"
// Traced entities have independent motion. A water patch keeps its
// horizontal coordinates and the previous frame's subgrid heights.
SG V previousPoint(Hit h,V point) {
    const float v=(h.uv&65535u)*(1.f/65535.f), w=(h.uv>>16)*(1.f/65535.f);
    if(h.instance+1u==params.waterMesh.instance) {
        point.y=waterMesh::previousHeight(params.waterMesh,h.primitive,v,w,point.y);
        return point;
    }
    if(h.instance+1u==params.sprayInstance) {
        const auto& q=params.sections[h.instance][h.primitive>>1];
        return point+cascade::sprayMotion(q,params.camera[C_TIME]-params.previous[C_TIME]);
    }
    if(!params.entityPrevious || h.t<0.f || h.instance!=params.entityInstance) return point;
    const float* corner=params.entityPrevious+12u*(h.primitive>>1);
    const unsigned tri=h.primitive&1u;
    const V a=read3(corner), b=read3(corner+3u*(1u+tri)), c=read3(corner+3u*(2u+tri));
    return a+(b-a)*v+(c-a)*w;
}
SG void writeMotion(uint3 id,int at,V world,bool direction,float gloss,V normal) {
    if(params.dlssOn) return;   // DLSS gets its own motion vectors (writeDlss)
    float px=0.f,py=0.f;
    bool ok=previousPixel(world,direction,px,py);
    if(params.motion) params.motion[at]=four(vec(px,py,gloss),ok?1.f:0.f);
    if(params.flow) {
        params.flow[2*at]=ok?id.x+.5f-px:0.f;
        params.flow[2*at+1]=ok?id.y+.5f-py:0.f;
    }
    if(params.normalGuide) params.normalGuide[at]=four(normal,0.f);
}
// DLSS Ray Reconstruction guides and motion from the jittered sample to its unjittered position in the
// previous frame (render pixels). The noisy colour is written by the finish pass.
SG void writeDlssGuides(uint3 id,int at,float jx,float jy,V world,bool direction,V diffuse,V specular,V normal,
                        float roughness,float depth) {
    if(!params.dlssOn) return;
    float px=0.f,py=0.f;
    bool ok=previousPixel(world,direction,px,py);
    // A distant surface loses its texture in the fog. Do not let RR demodulate
    // the horizon with a dark green leaf, including the guides behind glass.
    const float fade=params.pixelInfo[at].fog;
    diffuse=mix3(diffuse,gray(.5f),fade);
    specular=specular*(1.f-fade);
    // NGX (D3D/Vulkan convention) expects row 0 at the top: rows and the vertical motion flip.
    const auto space=reconstruction::space(params.flags,params.shaders.mask);
    diffuse=reconstruction::encode(space,diffuse);
    specular=reconstruction::encode(space,specular);
    const int x=int(id.x), y=params.height-1-int(id.y);
    surf2Dwrite(make_float4(diffuse.x,diffuse.y,diffuse.z,1.f),params.dlssSurface[1],x*16,y);
    surf2Dwrite(make_float4(specular.x,specular.y,specular.z,1.f),params.dlssSurface[2],x*16,y);
    surf2Dwrite(make_float4(normal.x,normal.y,normal.z,roughness),params.dlssSurface[3],x*16,y);
    surf2Dwrite(depth,params.dlssSurface[4],x*4,y);
    surf2Dwrite(make_float2(ok?px-(id.x+jx):0.f,ok?(id.y+jy)-py:0.f),params.dlssSurface[5],x*8,y);
}

// Primary surface replacement: the guides describe the surface seen through the glass or
// water, at its virtual position along the camera ray, with the interface's tint.
SG void guideBehind(unsigned pixel,V normal,V albedo,V f0,float alpha,float travelled) {
    const PixelInfo info=params.pixelInfo[pixel];
    const uint3 id=make_uint3(pixel%unsigned(params.width),pixel/unsigned(params.width),0u);
    const float jx=params.jitter[0], jy=params.jitter[1];
    const V eye=cameraOrigin(), view=rayDirection(params.camera,id.x+jx,id.y+jy);
    const V n=dot3(normal,view)<0.f?normal:-normal;
    const float distance=info.guideBase+travelled*info.virtualScale, rough=sqrtf(alpha);
    const V tint=vec(info.tintR,info.tintG,info.tintB);
    writeDlssGuides(id,int(pixel),jx,jy,eye+view*distance,false,albedo*tint,
                    specularAlbedo(f0,rough,fabsf(dot3(view,n)))*tint,n,rough,distance*dot3(view,read3(params.camera+3)));
}

// In the RR path the classic guide pointer can carry a short history of
// the optical ray, without enlarging the state of the radiance walk.
SG void opticalRay(unsigned at,const Surface& s,float distance,bool mirror,V dir) {
    if(params.dlssOn && params.guide && kind(s.material)==3)
        params.guide[at]=four(dir,mirror?-distance:distance);
}

// A spectral path may split into four dispersive lanes, reflect, or scatter
// in the liquid before reaching a solid. None of these stochastic events
// should switch the denoiser's normals and motion at a stationary pixel.
// Project a deterministic guide at the central wavelength. This ray does
// not contribute any radiance, nor does it change the physical depth.
SG bool interfaceGuide(unsigned at,V dir,Surface s,Media media) {
    // At most the entry and exit of a window plus a water surface.
    // Preserve the physical first hit for the compositor and the whole
    // air path to water for motion. Only the final submerged segment
    // is foreshortened in the apparent depth seen by reconstruction.
    PixelInfo& info=params.pixelInfo[at];
    float travelled=0.f;
    V tint=gray(1.f);
    for(int depth=0;depth<3;++depth) {
        const Boundary b=boundary(media,s.material,dot3(dir,s.ng)<0.f,s.contact);
        const Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,1,params.camera[C_TIME],params.waves,s.displaced);
        const bool mirror=f.fresnel>.5f;
        dir=mirror?f.reflected:f.refracted;
        tint=tint*(mirror?f.fresnel:1.f-f.fresnel);
        if(!mirror) media=b.next;
        opticalRay(at,s,info.guideBase+travelled,mirror,dir);
        const V o=interfaceOrigin(s,dir);
        const Hit h=trace(o,dir,FAR_RAY,OPTIX_RAY_FLAG_NONE,255u);
        if(h.t<0.f) {
            if(!media.current) info.displayKind=DISPLAY_OPTICAL_SKY;
            return false;
        }
        const Surface v=unpack(h,o,dir);
        if(!transmissive(v.material) || v.coverage>=.5f) {
            const float scale=!mirror && kind(s.material)==3?f.eta:1.f;
            info.virtualScale=scale;
            info.tintR=tint.x; info.tintG=tint.y; info.tintB=tint.z;
            const Bsdf bs=makeBsdf(v,-dir,mirror?b.from:b.to);
            guideBehind(at,bs.ns,bs.diffuse,immersion::normal(bs),v.alpha,travelled/scale+h.t);
            return true;
        }
        if(kind(s.material)==3 || !dielectric(v.material) || v.material==LIQUID_DROP || sampledBoundary(v)) break;
        tint=tint*segmentBeer(media.current,h.t);
        // A parallel window compresses its own inner segment. Do not
        // apply the same factor to the air behind the exit surface.
        travelled+=!mirror && !b.from && b.to?h.t*f.eta:h.t;
        s=v;
    }
    return false;
}

// DLSS reconstructs colour but not the depth the vanilla composite tests. With a fixed
// projection and terrain, keep the front of each pixel's jitter footprint. Do not feed
// this conservative depth back to motion, DLSS guides or light transport.
SG void compositeHit(int at,float z,bool moving=false) {
    if(!params.compositeDepth) return;
    if(params.dlssOn) {
        // Retire old minima once a fresh cycle covers the full footprint. Animated
        // cutouts (kelp, fire) can disappear without a terrain rebuild.
        float& cycle=params.compositeDepth[params.width*params.height+at];
        cycle=moving || params.depthCycle<0?z:fminf(z,cycle);
        if(!moving) {
            if(params.depthCycle>0) z=cycle;
            else if(params.staticFrames>0) z=fminf(z,params.compositeDepth[at]);
        }
    }
    params.compositeDepth[at]=z;
}
#include "../atmosphere/extent.cuh"
SG float primaryLimit(V dir,float radius) {
    float limit=radius*1.75f;
    if(landscape::active()) limit=fmaxf(limit,raster::landscapeLimit);
    // A fully fogged hit is indistinguishable from the vanilla background. Giving
    // RR a depth and a saturated colour there outlined otherwise invisible trees.
    const TerrainFog& fog=params.fog;
    if(fog.invRange>0.f && fog.alpha>=1.f && !customSky()) {
        const float scale=fog.sphere?1.f:fmaxf(sqrtf(dir.x*dir.x+dir.z*dir.z),fabsf(dir.y));
        limit=fminf(limit,fmaxf(.001f,(fog.start+1.f/fog.invRange)/scale));
    }
    return limit;
}
SG float lookVeil(float t) {
    const float u=fmaxf(t-8.f,0.f)/88.f;
    return params.fog.aerial*u*u/(1.f+u*u);
}
SG bool atmosphericLook() {
    return params.sky.map && params.fog.invRange>0.f && params.fog.alpha>=.999f;
}
SG float terrainFade(V dir,float t) {
    const TerrainFog& f=params.fog;
    const float d=f.sphere?t:t*fmaxf(sqrtf(dir.x*dir.x+dir.z*dir.z),fabsf(dir.y));
    float fade=f.alpha*smooth01((d-f.start)*f.invRange);
    // Keep blindness and dimension fog intact. Only the ordinary render-distance
    // curtain becomes horizontal: altitude alone must not erase the terrain.
    if(landscape::active() && f.alpha>=.999f && f.start+1.f/f.invRange>=.9f*params.camera[C_HORIZON]) {
        fade=landscape::streamedFade(dir,t);
    }
    // The daylight veil is a colour grade, never a probability of
    // seeing through an opaque primary hit. Resolve it before weather.
    return atmosphericLook()?fade:fade+(1.f-fade)*lookVeil(t);
}

#include "camera_starts.cuh"

extern "C" __global__ void __raygen__camera() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    if(params.dlssOn && params.guide) params.guide[at]={0.f,0.f,0.f,0.f};
    unsigned seed=hash32(at^hash32(unsigned(params.frame)+0x548de12u));
    const bool reference=params.flags&REFERENCE;
    float jx=reference?random01(seed):params.dlssOn?params.jitter[0]:.5f;
    float jy=reference?random01(seed):params.dlssOn?params.jitter[1]:.5f;
    V eye=cameraOrigin(),dir=rayDirection(params.camera,id.x+jx,id.y+jy);
    float radius=params.camera[C_RADIUS]>0.f?params.camera[C_RADIUS]:FAR_RAY;
    Hit h=trace(eye,dir,primaryLimit(dir,radius),OPTIX_RAY_FLAG_NONE,VIS_PRIMARY|VIS_LOOK);   // entities: rasterized by vanilla
    Media medium={params.liveMedium,0u};
    V sigmaS,sigmaT; float g;
    // A remote waterfall should not force a transport start on every
    // sky pixel or add a scattering branch to every glass interface.
    const bool foggy=!medium.current && (params.camera[C_FOG]>0.f ||
        (params.waves.mist.count && mist::any(params.waves.mist,eye,dir,h.t>=0.f?h.t:heightFog::miss)));
    // A streamed terrain edge is a camera aperture. In a volume it is
    // behind the in-scattering, so compositing clear sky over the final
    // radiance can punch a bright hole in dense fog. Sample this choice
    // on the original ray. Continuations still see the actual geometry.
    const bool skyEdge=foggy && h.t>=0.f && (params.fog.invRange>0.f?
        (customSky() && params.fog.alpha>=.999f):landscape::captured());
    if(skyEdge) {
        const float fade=params.fog.invRange>0.f?terrainFade(dir,h.t):landscape::fade(dir,h.t);
        if(fade>0.f) {
            unsigned choice=hash32(seed^0x4935c851u);
            if(random01(choice)<fade) h.t=-1.f;
        }
    }
    const bool cameraScatters=foggy || scatteringMedium(medium.current,sigmaS,sigmaT,g);
    // A custom illuminant or detector changes camera-visible sky as
    // well as its reflection. Both must use the same wavelength walk.
    const bool spectralSky=(params.flags&SPECTRAL_WALK) &&
        (graphics::active(params.shaders,graphics::Illuminant) || graphics::active(params.shaders,graphics::Sensor) ||
         (!params.sky.displayGlow && graphics::active(params.shaders,graphics::SkyBands)));
    // Absorbing media still attenuate the background with scattering off.
    if(h.t<0.f && !medium.current && !spectralSky && (!cameraScatters || (!reference && !foggy && !customSky()))) {
        // Legacy skies keep the game background. Atmospheric and HDRI skies own their primary misses.
        // Air haze still scatters on the way to surfaces. Replacing only the visible sky
        // with the traced one would leave a blue contour of vanilla fog along the canopy.
        const float pixel=!reference && stellar::visible(params.sky,dir)?
            stellar::footprint(params.camera,dir,params.width,params.height):0.f;
        const V sky=skyRadiance(dir,pixel,true)+keyRadiance(keyLight(),dir,eye);
        const float skyAlpha=customSky()?1.f:0.f;
        if(!params.dlssOn) {
            params.sample[at]=four(sky,skyAlpha);
            params.guide[at]={0,0,0,0};
            params.lighting[at]={0,0,0,0};
            params.reflectance[at]={0,0,0,0};
        }
        writeMotion(id,at,dir,true,0.f,-dir);
        params.accum[at]=four(sky,0.f);
        params.pixelInfo[at]={skyAlpha,0.f,1.f,1.f,1.f,1.f,0.f,0};
        compositeHit(at,raster::skyDepth);
        if(params.albedo) params.albedo[at]=four(gray(1.f),customSky()?1.f:0.f);
        writeDlssGuides(id,at,jx,jy,dir,true,gray(0.f),gray(0.f),-dir,1.f,raster::skyDepth);
#ifndef SG_PRIMARY
        if((params.flags&(RESTIR|RESTIR_GI)) && params.restirGeom) restirInvalid(at);
#endif
        return;
    }
    bool hitSomething=h.t>=0.f;
    Surface first;
    if(hitSomething) first=unpack(h,eye,dir);
#ifndef SG_PRIMARY
    if((params.flags&(RESTIR|RESTIR_GI)) && !reference && params.restirGeom) {
        // ReSTIR DI at an opaque primary surface (the walk uses it only if the camera ray reaches it unscattered);
        // ReSTIR GI needs the surface record as well
        if(hitSomething && !transmissive(first.material)) {
            if(params.flags&RESTIR) restirCamera(at,h,first,dir,hash32(seed^0x6a09e667u));
            else restirSurface(at,h,first,dir);
        } else restirInvalid(at);
    }
#endif
    // Leaf albedo in transport is R+T. A one-sided guide (R) overmeters a backlit
    // crown, while R+T lifts dense foliage too far. Split the difference in EV.
    V guideAlbedo=hitSomething?first.albedo:gray(1.f);
    if(hitSomething && first.leaf && !reference) guideAlbedo=guideAlbedo*sqrtf(1.f-first.layer.transmission());
    const auto guide=enqueueCamera(at,h,first,eye,dir,medium,cameraScatters,seed);
    float coverage=1.f, distance=0.f, guideClass=1.f, gloss=1.f;
    V normal=-dir, point=dir;
    if(hitSomething) {
        V travel=dir*h.t;
        float edge=fmaxf(fabsf(travel.x),fabsf(travel.z));
        if(!landscape::active()) edge=fmaxf(edge,fabsf(travel.y));
        float fade=sat((radius-edge)/(params.coverageBand>0.f?params.coverageBand:fmaxf(4.f,radius*.42f)));
        // (camera under water: no fade to vanilla's picture, which is its fog colour at that distance - see the depth below)
        coverage=params.camera[C_UNDERWATER]>.5f || kind(first.material)==8?1.f:fade*fade*(3.f-2.f*fade);
        const V n=paneWater(first)?first.ns:first.ng;
        normal=dot3(dir,first.ng)<0.f?n:-n;
        guideClass=kind(first.material)==3?2.f:dielectric(first.material)?1.5f:1.f;
        distance=h.t;
        point=first.point;
        gloss=1.f-sqrtf(dielectric(first.material)?first.boundaryAlpha:first.alpha);
    }
    if(params.albedo) params.albedo[at]=four(guideAlbedo,coverage);
    // Through glass or water the walk pass may replace the guides with the surface seen behind it:
    // keep the physical first-hit distance for aerial perspective. The
    // virtual guide offsets travel with the chosen transmission branch.
    params.pixelInfo[at]={coverage,h.t,guide.scale,guide.tint.x,guide.tint.y,guide.tint.z,0.f,0};
    if(!params.dlssOn) params.guide[at]=four(normal*guideClass,distance);
    // (a traced entity's pixel follows the entity, not the terrain behind it)
    const V was=hitSomething?previousPoint(h,point):point;
    writeMotion(id,at,was,!hitSomething,gloss,normal);
    // The composite is depth-tested against vanilla's depth buffer with the FIRST surface (glass and
    // water surfaces included), so geometry the tracer has not received yet is not painted over.
    // A camera under water sees nothing beyond the traced region through the water: a ray that leaves the region covers
    // vanilla's terrain behind it (drawn in vanilla's fog colour: a bright band along the horizon of every under-water view)
    // from where it leaves - its depth is that distance, not the sky's. Vanilla's entities in front of it stay visible.
    float missDepth=raster::skyDepth;
    if(!hitSomething && params.camera[C_UNDERWATER]>.5f)
        missDepth=radius/fmaxf(fabsf(dir.x),fmaxf(fabsf(dir.y),fabsf(dir.z)))*dot3(dir,read3(params.camera+3));
    compositeHit(at,hitSomething?h.t*dot3(dir,read3(params.camera+3)):missDepth,
                 hitSomething && first.displaced && params.waterMesh.heights);
    if(!skyEdge && hitSomething && params.fog.invRange>0.f) {
        // Use the primary hit, not a virtual point behind glass or the dilated depth for GL.
        const TerrainFog& f=params.fog;
        const float total=terrainFade(dir,h.t);
        if (params.edgeChanged && params.motion && f.alpha>=.999f && landscape::active() &&
            f.start+1.f/f.invRange>=.9f*params.camera[C_HORIZON] && landscape::changed(dir,h.t))
            params.motion[at].w=0.f;
        // Only RR needs the inverse film curve. Split its tail into coverage over the fogged
        // horizon to bound the inverse near white. OptiX applies the full fade after denoising.
        const float blend=params.dlssOn && !customSky() && f.alpha>=1.f ? fminf(total,.85f) : total;
        params.pixelInfo[at].fog=blend;
        if(total>blend) params.pixelInfo[at].coverage*=(1.f-total)/(1.f-blend);
    } else if(!skyEdge && hitSomething && landscape::captured()) {
        // A replay has no Minecraft RenderSystem to supply terrain fog.
        params.pixelInfo[at].fog=landscape::fade(dir,h.t);
    }
    if(params.flags&DENOISE) {
        // Reflections, water, glass and emissive sprites can move even with a stationary camera.
        if(hitSomething && (transmissive(first.material) || kind(first.material)==5 ||
                            (kind(first.material)==4 && !first.leaf) || first.alpha<.2f))
            params.pixelInfo[at].displayKind=DISPLAY_DYNAMIC;
        else if(hitSomething && first.leaf && first.alpha>=.7f && first.layer.transmission()>.49f)
            params.pixelInfo[at].displayKind=DISPLAY_LEAF;
    }
    if(hitSomething && h.instance+1u==params.sprayInstance) params.pixelInfo[at].displayKind=DISPLAY_SPRAY;
    if(params.dlssOn) {
        // Guides come from the first surface itself (deterministic per pixel, even when the camera
        // ray scattered in water first). Through clear glass or water they describe the surface seen
        // behind it, placed at its virtual position along the camera ray.
        // Mostly opaque texels of glass (frames of stained glass) are shaded as opaque surfaces.
        bool glass=hitSomething && dielectric(first.material) && first.coverage<.5f;
        V gNormal=normal, diffuse=gray(0.f), f0=gray(0.f);
        float rough=1.f, distance=hitSomething?h.t:0.f;
        // Water is included: describing its surface as a rough mirror (roughness 0.5, no albedo) told
        // the reconstruction that everything seen through it is blurry lighting, and it blurred it.
        if(glass) {
            if(first.material!=LIQUID_DROP && !sampledBoundary(first) &&
               (params.flags&SPECTRAL_WALK) && interfaceGuide(at,dir,first,medium)) return;
            // Use the physical depth and lobe width of a rough boundary.
            // A stochastic continuation behind it is not a stable motion guide.
            f0=gray(waterIndexKind(first.material) || paneWater(first)?.02f:kind(first.material)==6?.018f:.04f);
            rough=kind(first.material)==3?.05f:fmaxf(.02f,sqrtf(first.boundaryAlpha));
        } else if(hitSomething) {
            // Ray Reconstruction wants the normal the BRDF was shaded with (normal maps included).
            Bsdf m=makeBsdf(first,-dir,medium.current);
            diffuse=m.leaf?guideAlbedo:m.diffuse; f0=immersion::normal(m); rough=sqrtf(first.alpha); gNormal=m.ns;
        }
        float nv=fabsf(dot3(dir,gNormal));
        float depth=hitSomething?distance*dot3(dir,read3(params.camera+3)):raster::skyDepth;
        writeDlssGuides(id,at,jx,jy,was,!hitSomething,diffuse,hitSomething?specularAlbedo(f0,rough,nv):gray(0.f),
                        gNormal,rough,depth);
    }
}
