#pragma once
// An optical height field on the actual water triangles. Use the same surface and partial derivatives
// for ordinary paths, specular reconnection, the manifold solver, and all light/particle paths.
struct Slopes { float x,z,xx,xz,zx,zz; };
#include "ripple_spline.cuh"
#include "sea/surface.cuh"
#include "sea/filter.cuh"

SG int columnAt(const SurfaceGrid& g,V p) {
    if (!g.columns) return -1;
    const int x=int(floorf(p.x-g.x)), z=int(floorf(p.z-g.z));
    return unsigned(x)<unsigned(g.width) && unsigned(z)<unsigned(g.height) ? z*g.width+x : -1;
}
SG bool openToRain(const SurfaceGrid& grid,V p) {
    const int at=columnAt(grid,p);
    return at<0 || grid.columns[at].roof<=p.y+.075f;
}

#include "cascades.cuh"

// Interpolate the fetch (room for waves to grow) continuously across a block boundary.
// x = value, y/z = spatial derivatives. Missing terrain uses the open-water limit.
SG V waveExposure(const SurfaceGrid& grid,V p) {
    if (!grid.columns) return vec(1.f,0.f,0.f);
    const float x=p.x-grid.x-.5f,z=p.z-grid.z-.5f;
    const int i=int(floorf(x)), j=int(floorf(z));
    if (unsigned(i)>=unsigned(grid.width-1) || unsigned(j)>=unsigned(grid.height-1)) return vec(1.f,0.f,0.f);
    const auto* cell=grid.columns+j*grid.width+i;
    const float a=cell[0].fetch, b=cell[1].fetch, c=cell[grid.width].fetch, d=cell[grid.width+1].fetch;
    const float u=x-i,v=z-j,t=smooth01(u),s=smooth01(v);
    const float top=a+(b-a)*t, bottom=c+(d-c)*t;
    return vec(top+(bottom-top)*s, 6.f*u*(1.f-u)*((b-a)*(1.f-s)+(d-c)*s), 6.f*v*(1.f-v)*(bottom-top));
}

template<bool D> SG void legacySlopes(Slopes& slope,V p,float time,const float* phase) {
    const float pa=phase?phase[0]:.13f*time, pb=phase?phase[1]:-.11f*time;
    const float x=p.x+.35f*sinf(.21f*p.z+pa), z=p.z+.35f*sinf(.19f*p.x+pb);
    const float xz=.35f*.21f*cosf(.21f*p.z+pa), zx=.35f*.19f*cosf(.19f*p.x+pb);
    for (int i=0;i<5;++i) {
        const auto w=legacyTrain(i);
        const float k=2.f*PI/w.wavelength, omega=.55f*sqrtf(9.8f*k);
        const float th=k*(w.x*x+w.z*z)+1.7f*i+(phase?phase[i+2]:-omega*time);
        const float s=w.slope*cosf(th);
        slope.x+=s*w.x; slope.z+=s*w.z;
        if constexpr (D) {
            const float ds=-w.slope*sinf(th)*k;
            const float gx=ds*(w.x+w.z*zx), gz=ds*(w.x*xz+w.z);
            slope.xx+=gx*w.x; slope.xz+=gz*w.x; slope.zx+=gx*w.z; slope.zz+=gz*w.z;
        }
    }
}

// Compact C2 wave packet. Its group moves at a different speed than the individual crests.
// Smooth the centre of the radial distance so the normal and Jacobian remain finite even at impact.
template<bool D> SG void waveRing(Slopes& s,float x,float z,float radius,float width,float k,float phase,float height) {
    const float r2=x*x+z*z+.0004f;
    if (r2>(radius+width)*(radius+width)) return;
    const float r=sqrtf(r2), t=(r-radius)/width;
    if (fabsf(t)>=1.f) return;
    const float w=1.f-t*t, window=w*w*w, dw=-6.f*t*w*w/width;
    float sn,cs; sincosf(k*(r-radius)+phase,&sn,&cs);
    const float g=height*(window*k*cs+dw*sn)/r;
    s.x+=g*x; s.z+=g*z;
    if constexpr (D) {
        const float d2w=(30.f*t*t-6.f)*w/(width*width);
        const float h=height*((d2w-k*k*window)*sn+2.f*k*dw*cs);
        const float q=(h-g)/r2;
        s.xx+=g+q*x*x; s.xz+=q*x*z; s.zx+=q*x*z; s.zz+=g+q*z*z;
    }
}
#include "sea/showers.cuh"

SG float waveAttenuation(int i) { return i<3?.91f:i<6?.68f:.38f; }
SG V slopeBase(V face,bool displaced) {
    // The tessellated face already includes the long waves. Reconstruct
    // the complete optical normal in the original horizontal frame.
    return displaced?vec(0.f,face.y<0.f?-1.f:1.f,0.f):face;
}

// Share the spectrum, analytic train fallback and impact packets between spectral interfaces.
template<bool D>
SG_OPTICAL void surfaceSlopes(Slopes& s,V p,V face,const WaveField& f) {
    const float slope=1.f-fabsf(face.y);
    if(f.ocean.height) {
        const auto h=sea::surface<D>(p,f);
        s.x+=h.x; s.z+=h.z;
        if constexpr(D) {
            s.xx+=h.xx; s.xz+=h.xz; s.zx+=h.xz; s.zz+=h.zz;
        }
    } else {
        const V exposure=waveExposure(f.surface,p);
        // Reduce long waves in sheltered coves. Short capillary waves persist close to shore.
        for (int i=0;i<WAVE_TRAINS;++i) {
            const F4 w=f.train[i];
            const float depth=waveAttenuation(i);
            const float strength=1.f-depth*(1.f-exposure.x);
            const float theta=w.x*p.x+w.y*p.z+w.w;
            const float d=w.z*cosf(theta), a=strength*d;
            s.x+=a*w.x; s.z+=a*w.y;
            if constexpr (D) {
                const float q=-strength*w.z*sinf(theta);
                const float dx=q*w.x+depth*d*exposure.y, dz=q*w.y+depth*d*exposure.z;
                s.xx+=dx*w.x; s.xz+=dz*w.x; s.zx+=dx*w.y; s.zz+=dz*w.y;
            }
        }
    }
    if (slope>1.e-5f) {
        // Riffles travel down the slope of the real fluid mesh. Reversing a ray cannot reverse the flow.
        const float sign=face.y<0.f?-1.f:1.f;
        const float k=28.f*sign*rsqrtf(fmaxf(1.e-7f,1.f-face.y*face.y));
        // Snap wave vectors to a 64-block periodic domain for stable floating-origin rebasing.
        constexpr float step=2.f*PI/64.f;
        const float x=step*floorf(face.x*k/step+.5f),z=step*floorf(face.z*k/step+.5f);
        const float a=.0021f*smooth01(45.f*slope);
        const float t=x*(p.x+f.driftX+float(f.cellX%64))+z*(p.z+f.driftZ+float(f.cellZ%64))
                      -8.f*PI*(f.clock-floorf(f.clock));
        const float g=a*cosf(t);
        s.x+=g*x; s.z+=g*z;
        if constexpr (D) {
            const float q=-a*sinf(t);
            s.xx+=q*x*x; s.xz+=q*x*z; s.zx+=q*z*x; s.zz+=q*z*z;
        }
    }
    if(f.falls.offset) {
        const auto r=cascade::range(p,f);
        if(r.last!=r.first) cascade::impact<D,false>(s,p,f,r,0.f);
    }
    rainRipples<D>(s,p,f);
    if (f.impulses) {
        rippleSlopes<D>(s,p,f.impulses,f.wakes+(f.hullStamp!=0));
        return;
    }
    for (int i=0;i<f.wakes;++i) {
        const Wake w=f.wake[i];
        if (w.age<0.f || w.age>3.f || fabsf(p.y-w.y)>1.25f) continue;
        const float amp=.006f*w.strength*smooth01(w.age*12.f)*(1.f-smooth01(w.age/3.f))/(1.f+w.age);
        waveRing<D>(s,p.x-w.x,p.z-w.z,.07f+1.36f*w.age,.38f+.18f*w.age,20.f,-10.f*w.age,amp);
    }
}

template<bool D> SG V waveNormal(V n,V p,float time,const WaveField& field,V& ndx,V& ndy,V& ndz) {
    if constexpr (D) { ndx=ndy=ndz=gray(0.f); }
    if(time<0.f) return n;
    if(fabsf(n.y)<(field.count?.35f:.92f)) {
        if(field.falls.offset && fabsf(n.y)<.1f) {
            const auto r=cascade::range(p,field);
            if(r.first!=r.last) return cascade::normal<D>(p,n,field,r,ndx,ndy,ndz);
        }
        return n;
    }
    Slopes s{};
    if (field.count) surfaceSlopes<D>(s,p,n,field);
    else legacySlopes<D>(s,p,time,field.legacy);
    const V base=field.count?n*(1.f/n.y):vec(0.f,1.f,0.f);
    const V m=base-vec(s.x,0.f,s.z);
    const float inv=(n.y<0.f?-1.f:1.f)*rsqrtf(dot3(m,m));
    const V normal=m*inv;
    if constexpr (D) {
        const V mx=vec(-s.xx,0.f,-s.zx),mz=vec(-s.xz,0.f,-s.zz);
        ndx=(mx-normal*dot3(normal,mx))*inv;
        ndz=(mz-normal*dot3(normal,mz))*inv;
    }
    return normal;
}
SG V waterNormal(V n,V p,float time,const WaveField& field) {
    V x,y,z;
    return waveNormal<false>(n,p,time,field,x,y,z);
}
SG V waterNormalD(V n,V p,float time,const WaveField& field,V& x,V& z) {
    V y;
    return waveNormal<true>(n,p,time,field,x,y,z);
}

// The footprint on a distant horizontal patch is elongated along the
// projected viewing direction. Integrating a train over a matching Gaussian
// multiplies its amplitude by exp(-k^T C k / 2). Transfer the missing
// slope variance to the lobe instead of either deleting it or aliasing it.
SG V distantWaves(V p,V eye,float pixelSpan,const WaveField& field,float& alpha) {
    if(field.ocean.slopes) {
        const auto patch=sea::distant(p,eye,pixelSpan,field,alpha);
        alpha=patch.alpha;
        return patch.normal;
    }
    const V v=p-eye;
    const float scale=dot3(v,v)*(pixelSpan*pixelSpan/12.f);
    const float stretch=1.f/fmaxf(.0001f,v.y*v.y);
    float x=0.f,z=0.f,variance=0.f;
    #pragma unroll 1
    for(int i=0;i<WAVE_TRAINS;++i) {
        const F4 w=field.train[i];
        const float k2=w.x*w.x+w.y*w.y;
        const float kd=w.x*v.x+w.y*v.z;
        const float gain=expf(-.5f*scale*(k2+kd*kd*stretch));
        const float slope=w.z*gain*cosf(w.x*p.x+w.y*p.z+w.w);
        x+=slope*w.x;
        z+=slope*w.y;
        variance+=.5f*w.z*w.z*k2*(1.f-gain*gain);
    }
    // Match the median squared radius of the unresolved Gaussian slopes
    // to GGX. Its second moment itself is divergent.
    alpha=sqrtf(alpha*alpha+.69314718f*variance);
    return unit(vec(-x,1.f,-z));
}
