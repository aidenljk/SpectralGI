#pragma once
#include "../pupil.h"
// Camera coordinates are continuous, measured from the lower left of the
// unshifted sensor. A frame's jitter translates the entire filter support.
// Convert back to array indices only at deposition, including reconnections.
namespace bidir {

struct PixelPos { float x,y; };

// The Gaussian has sigma=R/2 and is truncated on the disk r<=R.
// Its radial CDF is (1-exp(-2*(r/R)^2))/diskMass. Use exactly two primary
// samples for either filter, including at the extreme tail.
constexpr float diskMass=.8646647167633873f;
template<class S> PixelPos filterOffset(S& rng) {
    const float u=rng.next(), v=rng.next();
    const float R=OFF.filterRadius;
    float x=u-.5f, y=v-.5f;
    if(R>.5f) {
        const float r=R*sqrtf(-.5f*logf(1.f-diskMass*u)), phi=2.f*PI*v;
        x=r*cosf(phi);
        y=r*sinf(phi);
    }
    return {x+OFF.filmShift[0],y+OFF.filmShift[1]};
}
template<class S> PixelPos pixelSample(S& rng,int x,int y) {
    const auto d=filterOffset(rng);
    return {x+.5f+d.x,y+.5f+d.y};
}

// The inverse filter for light tracing and PSSMLT. A film point outside
// the shifted support contributes nothing, even for a box filter.
template<class F> void filteredSplat(float x,float y,int W,int H,F&& add) {
    x-=OFF.filmShift[0];
    y-=OFF.filmShift[1];
    const float R=OFF.filterRadius;
    if(!(R>.5f)) {
        if(x>=0.f && x<W && y>=0.f && y<H) add(int(x),int(y),1.f);
        return;
    }
    const float inv=2.f/(R*R), norm=inv/(PI*diskMass);
    const int x0=max(0,int(ceilf(x-R-.5f))), x1=min(W-1,int(floorf(x+R-.5f)));
    const int y0=max(0,int(ceilf(y-R-.5f))), y1=min(H-1,int(floorf(y+R-.5f)));
    for(int j=y0;j<=y1;++j) for(int i=x0;i<=x1;++i) {
        const float dx=x-(i+.5f), dy=y-(j+.5f), d2=dx*dx+dy*dy;
        if(d2<=R*R) add(i,j,norm*expf(-d2*inv));
    }
}

// Jacobian from one unit of film area to solid angle. Pixel aspect
// need not be square when the physical gate differs from W/H.
SG float focalProduct() {
    const float twiceTan=2.f*params.camera[12];
    return (params.width/(twiceTan*params.camera[13]))*(params.height/twiceTan);
}
SG float pixelDensity(float focalXY,float cosine) {
    return cosine>0.f?focalXY/(cosine*cosine*cosine):0.f;
}
// Conditional on a pupil sample the lens is an off-axis pinhole.
// Sampling the same normalized pupil measure in *all* strategies
// cancels its density in each MIS ratio. We return the aperture
// average of radiance (fixed exposure, no artificial cos^4 falloff).
struct CameraRay { V origin, direction; };

SG PixelPos pupilPoint(const Lens& l,float u,float v) {
    const auto p=pupil::map(l,u,v);
    return {p.x,p.y};
}
template<class S> PixelPos samplePupil(S& rng) {
    if(!(OFF.lens.invFocus>0.f)) return {};
    const float u=rng.next(), v=rng.next();
    return pupilPoint(OFF.lens,u,v);
}
SG V pupilOrigin(const float* c,PixelPos a) {
    return read3(c)+read3(c+6)*a.x+read3(c+9)*a.y;
}
SG CameraRay primaryRay(PixelPos a,float px,float py) {
    const float* c=params.camera;
    const V right=read3(c+6), up=read3(c+9);
    const float x=(2.f*px/params.width-1.f)*c[12]*c[13]-a.x*OFF.lens.invFocus;
    const float y=(2.f*py/params.height-1.f)*c[12]-a.y*OFF.lens.invFocus;
    return {pupilOrigin(c,a),unit(read3(c+3)+right*x+up*y)};
}
// Inverse sensor projection for both light tracing and reconnection.
// rel starts on the pupil, not at the centre of the camera.
SG PixelPos projectSensor(const float* c,V rel,float z,PixelPos a,float invFocus) {
    const float sx=dot3(rel,read3(c+6))+z*(a.x*invFocus);
    const float sy=dot3(rel,read3(c+9))+z*(a.y*invFocus);
    return {(.5f+.5f*sx/(z*c[12]*c[13]))*params.width,
            (.5f+.5f*sy/(z*c[12]))*params.height};
}

struct Camera {
    V pos,fwd,right,up;
    float tanY=1.f,aspect=1.f,focalXY=1.f,margin=0.f;
    int W=1,H=1;

    void init() {
        pos=read3(params.camera); fwd=read3(params.camera+3);
        right=read3(params.camera+6); up=read3(params.camera+9);
        tanY=params.camera[12]; aspect=params.camera[13];
        W=params.width; H=params.height; focalXY=focalProduct();
        margin=OFF.filterRadius>.5f?OFF.filterRadius:0.f;
    }
    bool raster(V p,float& px,float& py,PixelPos a={}) const {
        const V rel=p-pupilOrigin(params.camera,a);
        const float z=dot3(rel,fwd);
        if(z<=1e-5f) return false;
        const auto film=projectSensor(params.camera,rel,z,a,OFF.lens.invFocus);
        px=film.x; py=film.y;
        const float x=px-OFF.filmShift[0], y=py-OFF.filmShift[1];
        return x>=-margin && y>=-margin && x<W+margin && y<H+margin;
    }
    // PSSMLT draws uniformly over exactly the domain used by raster().
    PixelPos uniform(float u,float v) const {
        return {OFF.filmShift[0]-margin+u*(W+2.f*margin),
                OFF.filmShift[1]-margin+v*(H+2.f*margin)};
    }
    float filmArea() const { return (W+2.f*margin)*(H+2.f*margin); }
    float pixelPdfW(V dir) const { return pixelDensity(focalXY,dot3(fwd,dir)); }
};

} // namespace bidir
