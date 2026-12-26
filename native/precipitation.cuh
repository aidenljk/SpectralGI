#pragma once
#include "shutter.cuh"
#include "streak_window.cuh"
#include "transport/particle_light.cuh"
// Near-field precipitation. A moving lattice stays anchored to world space. Each thread owns one
// drop/flake. Integrate the camera shutter as a projected capsule, not as independent per-pixel noise.
// The two raygens are independent of the integrator and do not perturb its random stream.
namespace precipitation {
constexpr unsigned WINDOW_MASK=VIS_PRIMARY|VIS_LOOK;
struct Pane {
    unsigned medium;
    V normal;
    float entry,thickness,airBeyond,rate;
};

// Restrict the real-time shortcut to opaque space. Use the four current
// primary distances enclosing this output pixel. Never read the GL
// composition minimum over past frames, a virtual refracted distance,
// or a depth predicted for the next frame.
SG bool consistentDepth(int px,int py,float distance,bool clear) {
    const int w=params.width,h=params.height;
    const int x=int(floorf((px+.5f)*(float(w)/params.rain.width)-params.jitter[0]));
    const int y=int(floorf((py+.5f)*(float(h)/params.rain.height)-params.jitter[1]));
    if(unsigned(x)>=unsigned(w-1) || unsigned(y)>=unsigned(h-1)) return false;
    const float margin=.02f+.02f*distance;
    bool agree=true;
    #pragma unroll
    for(int i=0;i<4;++i) {
        const float z=params.pixelInfo[(y+i/2)*w+x+(i&1)].guideBase;
        agree&=clear ? (z==0.f || z>distance+margin) : (z>0.f && z<distance-margin);
    }
    return agree;
}

// A drop can travel tens of pixels in one exposure. A visibility ray
// to its centre both paints over an occluder and misses drops emerging
// from behind it. Test the part of the trajectory seen by this detector
// pixel. Time is measured from the centre of the shutter interval.
SG bool visibleTap(V eye,V view,float depth,float seconds,const Pane& pane) {
    const float range=sqrtf(dot3(view,view));
    const V d=view*(1.f/range);
    if(!pane.medium) {
        const float t=depth*range;
        return t>TRACE_NEAR &&
               trace(eye,d,t,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT,WINDOW_MASK).t<0.f;
    }
    // The virtual image is projected once per drop. For a straight
    // pane follow the actual offset ray through the two support planes.
    // Tint, coverage and incident lighting vary per particle as before.
    const V g=pane.normal;
    const float cosine=-dot3(d,g);
    if(cosine<=.0001f) return false;
    const V glass=solveInterface(d,g,1.f,indexOf(pane.medium,1)).refracted;
    V o=eye;
    #pragma unroll 1
    for(int i=0;i<2;++i) {
        const V dir=i?glass:d;
        const float t=i?pane.thickness/-dot3(glass,g):pane.entry/cosine;
        const Hit h=trace(o,dir,t+.003f,OPTIX_RAY_FLAG_NONE,WINDOW_MASK);
        if(h.t<0.f || fabsf(h.t-t)>.003f || !sameMedium(pane.medium,materialOf(h))) return false;
        o=stepAlong(o+dir*h.t,g,i?d:glass);
    }
    const float air=pane.airBeyond+pane.rate*seconds;
    return air>0.f && trace(o,d,air/cosine,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT,WINDOW_MASK).t<0.f;
}
SG float random(unsigned key) { return float(hash32(key)>>8)*(1.f/16777216.f); }
SG void deposit(int i,float tau,V radiance) {
    // Exact fixed-point addition is order independent. Optical depths, not opacities, add.
    auto* base=reinterpret_cast<unsigned*>(params.rain.pixels)+4*i;
    const float w=fminf(8.f,tau)*65536.f;
    if (w<.5f) return;
    // Signed, linear sensor values can be outside the RGB gamut.
    atomicAdd(base+0,unsigned(__float2int_rn(clampf(radiance.x,-48.f,48.f)*w)));
    atomicAdd(base+1,unsigned(__float2int_rn(clampf(radiance.y,-48.f,48.f)*w)));
    atomicAdd(base+2,unsigned(__float2int_rn(clampf(radiance.z,-48.f,48.f)*w)));
    atomicAdd(base+3,__float2uint_rn(w));
}
// Give all lamp visibility paths the same floating-point projection
// and fixed-point rounding. Inlining here can specialize the raster loop
// across the emitter branch and change the silhouette as lights switch.
static __device__ __noinline__ void streak(V eye,V rel,V velocity,float shutter,float size,float attenuation,V radiance,
                                           const Pane& pane,bool clear) {
    const int w=params.rain.width,h=params.rain.height;
    const float* cam=params.camera;
    const V forward=read3(cam+3);
    const float z=dot3(rel,forward);
    if (z<.28f) return;
    const float invX=.5f*w/(z*cam[12]*cam[13]),invY=.5f*h/(z*cam[12]);
    // Off-axis pinhole. A point on the focus plane has the same
    // projection for every origin on the aperture.
    const float shift=z*params.rain.invFocus;
    const float x=.5f*w+invX*(dot3(rel,read3(cam+6))+shift*params.rain.pupilX);
    const float y=.5f*h+invY*(dot3(rel,read3(cam+9))+shift*params.rain.pupilY);
    const V movement=(velocity-rel*(dot3(velocity,forward)/z))*shutter;
    const float dx=invX*dot3(movement,read3(cam+6)),dy=invY*dot3(movement,read3(cam+9));
    const float blur=.56f+fminf(2.4f,.60f/fmaxf(.35f,z));
    const float r=fminf(9.f,size*invY);
    const float width=sqrtf(r*r+blur*blur);
    const float a=r/width;
    const float opacity=attenuation*a*a*smooth01((z-.32f)*.9f);
    if (opacity<.00008f) return;
    // Rasterise a strip along its major axis. Bounds stay small for near-camera streaks.
    const bool vertical=fabsf(dy)>fabsf(dx);
    const float u=vertical?y:x, v=vertical?x:y;
    const float du=vertical?dy:dx, dv=vertical?dx:dy;
    const ShutterKernel response=shutterKernel(du,dv,width);
    const float interval=response.length>0.f?shutter*response.invWidth/response.length:0.f;
    const float rate=dot3(velocity,forward);
    const bool reuse=params.pixelInfo && params.dlssOn && !pane.medium &&
                     !params.offline && !(params.flags&REFERENCE);
    const V axisX=read3(cam+6)*(2.f*cam[12]*cam[13]/w);
    const V axisY=read3(cam+9)*(2.f*cam[12]/h);
    const V lens=forward-(read3(cam+6)*params.rain.pupilX+read3(cam+9)*params.rain.pupilY)*params.rain.invFocus;
    const int left=max(0,int(floorf(u-.5f*fabsf(du)-width))),right=min((vertical?h:w)-1,int(ceilf(u+.5f*fabsf(du)+width)));
    for(int i=left;i<=right;++i) {
        const float row=i+.5f-u;
        const float centre=v+(fabsf(du)>.001f?clampf(row/du,-.5f,.5f)*dv:0.f);
        const int lo=max(0,int(floorf(centre-1.47f*width))),hi=min((vertical?w:h)-1,int(ceilf(centre+1.47f*width)));
        for(int j=lo;j<=hi;++j) {
            const float col=j+.5f-v;
            const float tau=opacity*shutterWeight(response,row,col);
            if(tau<.5f/65536.f) continue;
            const int px=vertical?j:i,py=vertical?i:j;
            const V view=lens+axisX*(px+.5f-.5f*w)+axisY*(py+.5f-.5f*h);
            const float sec=clampf((response.axisU*row+response.axisV*col)*interval,-.5f*shutter,.5f*shutter);
            const float depth=z+rate*sec;
            if(reuse && depth>TRACE_NEAR && consistentDepth(px,py,depth*sqrtf(dot3(view,view)),clear)) {
                if(clear) deposit(py*w+px,tau,radiance);
            } else if(visibleTap(eye,view,depth,sec,pane))
                deposit(py*w+px,tau,radiance);
        }
    }
}
// Stratify by emitting face, then spend one shadow ray on a reservoir selected
// by phase-weighted incident radiance. Drawing one random face made isolated
// streaks flash whenever the sample landed on a bright texel of a small lamp.
// Offline development averages eight independent visibility estimates.
SG V particleLights(V p,V d,float g,unsigned key) {
    const int cell=lightCellOf(p);
    if (cell<0) return gray(0.f);
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    if (slots[0].index==0xffffffffu) return gray(0.f);
    unsigned rng=hash32(key^0xb32cd07du);
    V result=gray(0.f);
    const int samples=params.rain.samples>0?8:1;
    #pragma unroll 1
    for(int j=0;j<samples;++j) {
        float sum=0.f,best=0.f;
        V rgb=gray(0.f),segment=gray(0.f),direction{};
        EmitterSite lamp{};
        float scale=0.f;
        #pragma unroll 1
        for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k) {
            // One stratified sample from each disjoint light range.
            float probability;
            const int face=sampleLightRange(slots,k,rng,probability);
            const Emitter& e=params.emitters[face];
            const float a=random01(rng),b=random01(rng),c=random01(rng);
            V target,n;
            const auto coord=emitterPoint(e,a,b,c,target,n);
            const V delta=target-p;
            const float d2=dot3(delta,delta);
            if(d2<=1e-6f || dot3(n,delta)>=0.f) continue;
            const V wi=delta*rsqrtf(d2);
            const float phase=atmosphere::phase(g,clampf(dot3(wi,d),-1.f,1.f));
            const V light=emitterRadiance(e,coord);
            const float geometry=phase*e.corner.w*(-dot3(n,wi))/(d2*probability);
            const float score=luminance(light*geometry);
            if(!(score>0.f)) continue;
            sum+=score;
            if(random01(rng)*sum<score) {
                best=score;
                rgb=light;
                direction=wi;
                lamp={target,n};
                scale=geometry;
                segment=offsetPoint(target,n,-wi)-p;
            }
        }
        const float len=sqrtf(dot3(segment,segment));
        if(best>0.f && len>1.e-5f &&
           trace(p,segment*(1.f/len),len,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT).t<0.f) {
            // Keep the proposal independent of the observer. Develop
            // only the chosen visible source, before applying geometry.
            if(spectralReadout()) rgb=detect(rgb,direction,LampSource,lamp,0.f,key);
            result=result+(rgb*scale)*(sum/best);
        }
    }
    return result*(1.f/samples);
}
// Find a single plane-parallel glass wall along the chord, then check
// all three segments of the actual path. A wet spot can be several drops
// away from the point hit by the original straight probe.
SG bool throughWindow(Hit hit,V eye,V point,V& d,V& image,V& velocity,V& filter,Pane& pane) {
    const unsigned m=materialOf(hit);
    if(kind(m)!=1 && kind(m)!=2 && kind(m)!=6) return false;
    const V span=point-eye;
    const auto first=unpack<SurfaceRead::Boundary>(hit,eye,d);
    const V g=first.ng;
    if(dot3(g,d)>=-.0001f || first.contact) return false;
    const float entry=-dot3(first.point-eye,g),height=-dot3(span,g);
    const V probe=stepAlong(first.point,g,-g);
    const float remaining=dot3(probe-point,g);
    if(remaining<=.001f) return false;
    const Hit other=trace(probe,-g,remaining,OPTIX_RAY_FLAG_NONE,WINDOW_MASK);
    if(other.t<0.f || !sameMedium(m,materialOf(other))) return false;
    const auto back=unpack<SurfaceRead::Boundary>(other,probe,-g);
    if(back.contact || dot3(g,back.ng)>-.99999f) return false;
    const float thick=dot3(first.point-back.point,g);
    if(!(thick>.0005f && height-thick>entry)) return false;
    const float n=indexOf(m,1);
    const auto projected=projectWindow(span,velocity,g,thick,n);
    d=unit(projected.air);
    const V glass=unit(projected.glass);
    const float a=entry*sqrtf(dot3(projected.air,projected.air));
    const float b=thick*sqrtf(dot3(projected.glass,projected.glass));
    V o=eye;
    float mask=1.f;
    #pragma unroll 1
    for(int i=0;i<2;++i) {
        const V dir=i?glass:d;
        const Hit h=trace(o,dir,(i?b:a)+.003f,OPTIX_RAY_FLAG_NONE,WINDOW_MASK);
        if(h.t<0.f || !sameMedium(m,materialOf(h))) return false;
        const Surface s=unpack(h,o,dir);
        if(s.contact || sampledBoundary(s) || dot3(i?-g:g,s.ng)<.99999f ||
           fabsf(dot3(s.point-(i?back.point:first.point),g))>.001f) return false;
        mask*=1.f-s.coverage;
        o=stepAlong(s.point,g,i?d:glass);
    }
    const float last=dot3(point-o,d);
    if(last>TRACE_NEAR && trace(o,d,last,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT,WINDOW_MASK).t>0.f) return false;
    const float t=1.f-solveInterface(d,g,1.f,n).fresnel;
    filter=segmentBeer(m,b)*(mask*t*t);
    pane={m,g,entry,thick,height-entry-thick,-dot3(velocity,g)};
    image=projected.relative;
    velocity=projected.velocity;
    return maximum(filter)>1.e-6f;
}

extern "C" __global__ void __raygen__precipitate() {
    constexpr int W=RAIN_GRID;
    const auto id=optixGetLaunchIndex();
    const int layer=id.y/(W*W),lane=layer%RAIN_LAYERS;
    const Drift& grid=params.rain.layers[layer];
    const int i=int(id.x)-W/2,j=int(id.y%W)-W/2,k=int((id.y/W)%W)-W/2;
    // The local stencil is much smaller than any vertical period.
    int y=grid.y+j;
    if(y<0) y+=grid.periodY;
    if(y>=grid.periodY) y-=grid.periodY;
    const unsigned key=hash32((unsigned(grid.x+i)&1048575u)*0x9e3779b9u ^ unsigned(y)*0x85ebca6bu ^
                              (unsigned(grid.z+k)&1048575u)*0xc2b2ae35u ^ unsigned(lane)*0x7f4a7c15u);
    const float* cam=params.camera;
    const auto* region=params.waves.climate;
    const bool snow=params.rain.phases==climate::Snow || layer>=RAIN_LAYERS;
    const float strength=sat(region?cam[C_RAIN]:fabsf(cam[C_PRECIP]))*clampf(cam[C_RAIN_SCALE],0.f,3.f);
    if (random(key+73u)>=grid.probability) return;
    V r=vec(i+random(key+1)-grid.dx,j+random(key+2)-grid.dy,k+random(key+3)-grid.dz);
    V velocity=vec(grid.vx,grid.vy,grid.vz);
    if (snow) {
        float a,b;
        sincosf(params.rain.sway+2.f*PI*random(key+4),&a,&b);
        r=r+vec(.31f*a,.08f*b,.23f*b);
        velocity=velocity+vec(.4805f*b,-.124f*a,-.3565f*a);
    }
    const V p=cameraOrigin()+r;
    const V right=read3(cam+6),up=read3(cam+9);
    const V offset=right*params.rain.pupilX+up*params.rain.pupilY;
    const V eye=cameraOrigin()+offset;
    r=r-offset;
    const float zl=dot3(r,read3(cam+3)),d2=dot3(r,r),shift=zl*params.rain.invFocus;
    if (zl<.32f || d2>400.f || fabsf(dot3(r,up)+shift*params.rain.pupilY)>zl*cam[12]+.45f ||
        fabsf(dot3(r,right)+shift*params.rain.pupilX)>zl*cam[12]*cam[13]+.45f) return;
    if (!openToRain(params.waves.surface,p)) return;
    // Evaluate where the particle is, before refraction and shutter
    // projection. The two optical depths add before development.
    const float coverage=region?region->weight(snow?climate::Snow:climate::Rain,p.x,p.y,p.z):1.f;
    if(!(coverage>0.f)) return;
    const float distance=sqrtf(d2);
    // Keep the low bits of the projection across floating-origin shifts.
    // Computing (origin+r)-(origin+offset) rounds twice at world scale.
    V d=r*(1.f/distance),image=r,tint=gray(1.f);
    float visibility=1.f,projectedArea=3.f*distance/zl;
    // The lamp and sky see the physical particle. Only the detector
    // sees its virtual image through the window.
    const Hit barrier=trace(eye,d,distance,OPTIX_RAY_FLAG_NONE,WINDOW_MASK);
    const unsigned first=barrier.t>0.f?kind(materialOf(barrier)):0;
    Pane pane{};
    if(first==1 || first==2 || first==6) {
        if(!throughWindow(barrier,eye,p,d,image,velocity,tint,pane)) return;
        const float c=dot3(d,read3(cam+3));
        if(c<=0.f) return;
        projectedArea=3.f/c;
        // Split neutral attenuation from the colour of the glass. A
        // darker pane attenuates the streak without erasing its own glare.
        visibility=maximum(tint);
        tint=tint*(1.f/visibility);
    }
    const float rand=random(key+7u),aa=random(key+29u);
    const float fade=smooth01((20.f-distance)*.20f)*smooth01((grid.ceiling-p.y)*.08f);
    if(fade<=0.f) return;
    const KeyLight keyLightHere=keyLight();
    const float mu=sat(dot3(keyLightHere.dir,d));
    const V envDir=unit(vec(d.x,.68f+rand,d.z));
    const V ambient=skyRadiance(envDir);
    const float albedo=snow?.85f:.53f,lift=fmaxf(.0002f,cam[C_AMBIENT]);
    V L=spectralReadout()?detect(ambient,envDir,EnvironmentSource,{},lift/albedo,key)*albedo:
                          ambient*albedo+gray(lift);
    V beam=keyLightHere.E*cloudT(p,keyLightHere.dir);
    if (maximum(beam)>1.e-6f && trace(p,keyLightHere.dir,FAR_RAY,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT).t<0.f) {
        if(spectralReadout()) beam=detect(beam,keyLightHere.dir,KeySource,{},0.f,key);
        L=L+beam*((snow?.126f:.042f)+.23f*powf(mu,18.f));
    }
    if (params.emitterCount) L=L+particleLights(p,d,snow?.16f:.6f,key);
    float radius=snow?.007f+.015f*rand:grid.radius;
    float shutter=params.rain.shutter;
    if(params.shaders.mask&graphics::ParticleStages) {
        // Neither pass moves the particle through a wall. Its local
        // phase, trajectory and window remain shared with the unedited
        // layer. Window tint and attenuation follow the radiance edit.
        graphics::Inputs in{};
        in.position=graphics::materialPosition(p);
        in.dir=d;
        in.source=vec(float(!snow),float(snow),coverage);
        if(graphics::active(params.shaders,graphics::Streak)) {
            in.value=gray(1.f);
            const V scale=graphics::evaluate(params.shaders,graphics::Streak,in);
            visibility*=clampf(scale.x,0.f,2.f);
            radius*=clampf(scale.y,.25f,2.f);
            shutter*=sat(scale.z);
            if(!(visibility>0.f)) return;
        }
        if(graphics::active(params.shaders,graphics::Precipitation)) {
            in.value=L;
            L=graphics::bound(graphics::evaluate(params.shaders,graphics::Precipitation,in),spectralReadout()?-1.e7f:0.f,1.e7f);
        }
    }
    // Integral of the compact PSF is pi*r^2/3. Projected area of a
    // sphere also grows by sec(theta) away from the optical axis.
    const float tau=coverage*fade*(snow?2.55f*(.46f+.54f*aa)*fminf(1.7f,.7f+.30f*strength):projectedArea);
    streak(eye,image,velocity,shutter,radius,tau*visibility,(L*tint)*(.78f+.48f*aa),pane,barrier.t<=0.f);
}

extern "C" __global__ void __raygen__rainDevelop() {
    const auto id=optixGetLaunchIndex();
    const int i=id.x+id.y*params.rain.width;
    const auto& a=params.rain;
    F4 v=developedParticle(a.pixels+i);
    if(!a.exposure) {
        a.pixels[i]=v;
        return;
    }
    // Resolve each pupil's opacity *before* averaging. Averaging optical
    // depth would turn a partially visible dense flake into a dark halo.
    if(a.sample) {
        const F4 u=a.exposure[i];
        v.x+=u.x; v.y+=u.y; v.z+=u.z; v.w+=u.w;
    }
    if(a.sample+1==a.samples) {
        const float k=1.f/a.samples;
        v.x*=k; v.y*=k; v.z*=k; v.w*=k;
    }
    a.exposure[i]=v;
}
} // namespace precipitation
