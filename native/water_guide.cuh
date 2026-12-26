#pragma once
// Defensive directional sampling of a small distant light seen through a wavy water interface.
// Predict the direction at the underwater vertex, *without* deciding whether the path exists.
// The actual ray still traverses geometry, samples the interface and all scattering events.
// A bad prediction, extra roots, overhangs or a stale surface cache affect variance only.
#include "sheet_sun.cuh"

// A scattering collision can interrupt a high-density solar proposal.
// Its incoming throughput can be tiny even when the next, very forward
// event sees the entire disc. Avoid amplifying the few survivors by a
// second inverse of that density. The returned probability still divides
// the weight exactly once. .85 keeps a finite tail in a closed tank and
// bounds the roulette gain for these events to 1.177 before user overrides.
SG float solarSurvival(float estimate,bool volume) {
    return volume && estimate>0.f?clampf(estimate,.85f,1.f):fminf(estimate,1.f);
}

// Probability of proposing the refracted solar disk on a water-covered
// surface, before live path roulette. Keep the two decisions consistent.
constexpr float WaterSurfaceSun=.43f;
struct SolarGuide {
    V flat;
    sunlight::Disk core;
    float broad, narrow, blend, fraction;
    unsigned char mirrors=0;
    bool vertical=false;
    unsigned char glint=0; // conditional mirror mass in 1/256ths, air side only
#ifndef SPECTRALGI_PACKET
    sunlight::Disk side{};
    float sideMass=0.f;
#endif
    unsigned char images=0; // air mask or Inside for a solid, broad stores 1-cos(half-angle)
};
#include "shore_sun.cuh"
#include "glass_guide.cuh"

// The normalized projected GGX density on the hemisphere is used directly as a distribution of
// directions (no half-vector Jacobian). Evaluate sin^2 with a cross product for sub-degree lobes.
SG float solarLobe(V axis,V d,float radius) {
    const float c=dot3(axis,d);
    if (c<=0.f) return 0.f;
    const V s=cross3(axis,d);
    const float v=dot3(s,s)+(c*radius)*(c*radius);
    return (c*radius*radius)/(PI*v*v);
}
SG V sampleSolarLobe(V axis,float radius,unsigned& seed) {
    const float u=random01(seed);
    float sp,cp;
    sincosf(2.f*PI*random01(seed),&sp,&cp);
    const float r=radius*sqrtf(u);
    return unit(toWorld(frameOf(axis),vec(r*cp,r*sp,sqrtf(1.f-u))));
}
#include "tank_sun.cuh"
SG V sampleSolar(const SolarGuide& g,unsigned& seed) {
    if(g.images) return windowSun::sample(g,seed);
    if(g.mirrors && random01(seed)<tankSun::share(g)) return tankSun::sample(g,seed);
    if (g.blend>0.f && random01(seed)<g.blend) {
        if(g.vertical) return sunlight::sheet::sample(g.core,seed);
        return g.core.inverse!=0.f?sunlight::sample(g.core,seed):sampleSolarLobe(g.core.center,g.narrow,seed);
    }
    return sampleSolarLobe(g.flat,g.broad,seed);
}
SG float solarMix(const SolarGuide& g,float p,V wi) {
    if (g.fraction<=0.f) return p;
    if (g.images) return (1.f-g.fraction)*p+g.fraction*windowSun::density(g,wi);
    const float a=solarLobe(g.flat,wi,g.broad);
    const float b=g.blend<=0.f?a:g.vertical?sunlight::sheet::density(g.core,wi):
                  g.core.inverse!=0.f?sunlight::density(g.core,wi):solarLobe(g.core.center,wi,g.narrow);
    float beam=(1.f-g.blend)*a+g.blend*b;
    if(g.mirrors) {
        const float w=tankSun::share(g);
        beam=(1.f-w)*beam+w*tankSun::density(g,wi);
    }
    return (1.f-g.fraction)*p+g.fraction*beam;
}

// In a deep, short-wave field the fixed point can be locally stable
// while several *other* surface points also map to the solar disc. Shift
// probability to the broad proposal as folds become common. Keep both
// lobes alive and use this same weight for generation and reverse density.
SG float solarCoreShare(float movement,float folds,int guide) {
    const float local=.76f-.38f*sat(movement*32.f);
    return guide>=6?local*(1.f-.7f*sat((folds-1.5f)*(2.f/3.f))):local;
}

SG_WATER_CALL
SolarGuide waterSolarGuide(V p,float n,const KeyLight& k,bool medium,bool packet=false) {
    // The interval covers the response of the visible bands from violet to
    // red. Only this proposal uses a representative range. The actual
    // interface still evaluates the sampled index for every wavelength.
    const float span=packet && OFF.waterGuide>=2?.00284f:0.f;
    if(span>0.f) n=1.f/.74865f;
    const V up=vec(0.f,1.f,0.f);
    const V flat=-solveInterface(-k.dir,up,1.f,n).refracted;
    const float t=params.camera[C_TIME];
    const WaveField& f=params.waves;
    SolarGuide g{flat,{},t<0.f?.0028f:.023f+.035f*(1.f-k.dir.y),.004f,0.f,medium?.37f:WaterSurfaceSun};
#ifndef SPECTRALGI_PACKET
    if(OFF.waterGuide>=4 && (OFF.windows.image[0].rect.z>0.f || OFF.windows.image[1].rect.z>0.f) && flat.y>.01f) {
        // First refract to the estimated water level, then project along a
        // reflected sun direction. The lookup never substitutes for tracing.
        const int at=columnAt(f.surface,p);
        const float height=at<0?0.f:clampf(f.surface.columns[at].water-p.y,0.f,80.f);
        for(int i=0;i<2;++i) {
            const V l=mirrorAxis(k.dir,i+1),X=p+mirrorAxis(flat,i+1)*(height/flat.y);
            if(windowSun::contains(OFF.windows.image[i],X.x,X.y,X.z,l.x,l.y,l.z))
                g.mirrors|=1u<<i;
        }
    }
#endif
    if(f.falls.offset && OFF.waterGuide>=2 && sunlight::sheet::find(g.core,p,k.dir,1.f/n,f)) {
        g.vertical=true;
        g.blend=.93f;
        return g;
    }
    const int i=columnAt(f.surface,p);
    const float height=i<0?-1.f:f.surface.columns[i].water-p.y;
#ifndef SPECTRALGI_PACKET
    if(OFF.waterGuide>=4) tankSun::project(g,p,height,n,k,span);
#endif
    const float h=t<0.f?0.f:(OFF.waterGuide>=15?sunlight::projectedDepth(f.surface,p,flat,height):height);
    if (t>=0.f && !(h>0.f && h<80.f)) return g;
    // A single local inverse wastes most of the wide proposal's mass
    // when rain ripples or many short waves fold the surface map. The
    // shortest train's curvature tracks the strength of the wind spectrum.
    const F4 high=f.train[WAVE_TRAINS-1];
    const float curvature=f.ocean.height?f.ocean.curvature:f.count?high.z*(high.x*high.x+high.y*high.y):0.f;
    const float folds=h*(curvature+f.rain*1.2f)*(.58f+.52f*(1.f-k.dir.y));
    // Keep the launch parameter aggregate in its native address space.
    // A nullable pointer to params.waterMesh lost the refit branch in
    // the interactive PTX build. Test the actual lookup table.
    WaterMeshBuild mesh=params.waterMesh;
    if(OFF.waterGuide<5 || OFF.waterGuide==6) mesh.top=nullptr;
    if (OFF.waterGuide>=2 && folds<.67f) {
        const Frame light=frameOf(k.dir);
        g.blend=sunlight::project(g.core,p,h,flat,k.dir,light.t,light.b,sqrtf(2.f*k.oneMinusCos),1.f/n,t,f,span,mesh);
        if(g.blend>0.f) {
            // Test a more local tail for a smooth surface with a
            // reliable projected disc. The wide BSDF retains support.
            if(OFF.waterGuide>=16 && t>=0.f && g.blend>.3f) {
                const V center=unit(g.core.center);
                const V r=center-flat;
                g.broad=fminf(g.broad,.0075f+.83f*sqrtf(dot3(r,r))+.018f*folds);
                g.flat=center;
            }
            return g;
        }
    }
    if(t<0.f) return g;
    // Two cheap fixed-point steps. Increase the angular bandwidth when the iterate moves
    // (a deep pool, grazing sun or capillary waves). The flat lobe always spans other roots.
    V d=flat;
    for (int it=0;it<2;++it) {
        V X=p+d*(h/d.y);
        if(mesh.top) {
            const float y=sunlight::surface(mesh,X,p.y+h).y;
            if(y<=p.y) return g;
            X=p+d*((y-p.y)/d.y);
        }
        const V N=waterNormalAt(up,X,t);
        if (dot3(k.dir,N)<.015f) return g;
        const V next=-solveInterface(-k.dir,N,1.f,n).refracted;
        if (next.y<.12f) return g;
        const V delta=next-d;
        if (it) {
            const float dx=sqrtf(dot3(delta,delta));
            g.narrow=fminf(.042f,.0028f+.72f*dx);
            g.blend=solarCoreShare(dx,folds,OFF.waterGuide);
            g.core.center=next;
        }
        d=next;
    }
    return g;
}

// Both camera walks must choose the same guide for a packet. Once a
// dispersive event has selected a band, centre the disk on that index.
// User-defined dispersion may not follow the built-in water spectrum.
SG SolarGuide solarAtVertex(V p,const KeyLight& key,const Wavelengths& w,int band,const Scatter& vertex) {
    const bool spread=OFF.waterDispersion && !band && !singleWavelength(w) &&
                      !graphics::active(params.shaders,graphics::Indices);
    SolarGuide g=waterSolarGuide(p,spectralIndex(3u,laneWavelength(w,band)),key,vertex.medium,spread);
#ifndef SPECTRALGI_PACKET
    if(!vertex.medium && g.mirrors && !vertex.bsdf.leaf && !vertex.bsdf.layer.transmission()) {
        // A dry cell across an opaque receiver also looks like the
        // edge of a tank. Do not spend a third of the beam samples
        // pointing straight through that wall. A glancing image, or
        // another reflection nearer the corner, can still be useful.
        const V n=vertex.bsdf.ng;
        const float limit=-3.f*mirrorRadius(g);
        if(g.sideMass>0.f && dot3(n,g.side.center)<-2.f*(fabsf(dot3(n,g.side.u))+fabsf(dot3(n,g.side.v))))
            g.sideMass=0.f;
        if(!g.sideMass) {
            if((g.mirrors&1) && dot3(n,mirrorAxis(g.flat,1))<limit) g.mirrors&=~(1u|tankSun::Corner);
            if((g.mirrors&2) && dot3(n,mirrorAxis(g.flat,2))<limit) g.mirrors&=~(2u|tankSun::Corner);
        }
    }
#endif
    return g;
}

// The sun occupies a tiny solid angle, but a deterministic dielectric
// already tells us when it points straight into the disc. Resolve that
// reflection and its transmission separately. At the rear of a vertical
// sheet, a second class of glints leaves through the front of the sheet.
// This test only requests a split. Both branches still trace the scene.
SG bool possibleGlint(const Interface& hit,const Boundary& b,const Surface& sf,
                      const KeyLight& light,int depth,int events) {
    if(!b.from) return inKeyCone(light,hit.reflected);
    if(kind(sf.material)!=3 || depth || events!=1 || kind(b.from)!=3 || b.to || fabsf(sf.ng.y)>.1f ||
       !params.waves.falls.offset) return false;
    sunlight::Disk d{};
    return sunlight::sheet::find(d,sf.point,light.dir,.74865f,params.waves) &&
           sunlight::sheet::density(d,hit.reflected)>.10f;
}
