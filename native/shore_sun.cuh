#pragma once
// Directional proposal for the sun reflected in water, viewed from
// air. The survey predicts a horizontal interface. Its presence, exact
// normal, spectral Fresnel and shadowing are decided by the traced path.
namespace shore {
constexpr unsigned char Pool=16;

// A glint occupies a small solid angle. When the actual reflected
// direction is in that cone, spend more of this trial on reflection.
// The complementary branch retains its exact conditional power.
SG float reflectionChance(float F,bool glint) {
    return glint && F>0.f && F<.9f?.75f+.25f*F:F;
}
SG float branchWeight(float F,float probability,bool reflected) {
    if(F==probability) return 1.f;
    return reflected?F/probability:4.f; // (1-F)/(1-probability)
}


SG float estimate(const SurfaceGrid& grid,V p,V d,float level) {
    const float height=p.y-level;
    if(!(height>.002f && height<160.f)) return 0.f;
    const int at=columnAt(grid,p-d*(height/d.y));
    return at>=0 && fabsf(grid.columns[at].water-level)<.35f?height:0.f;
}

SG_OPTICAL float depth(const SurfaceGrid& grid,V p,V d) {
    // A receiver can be above an entirely dry bank. Try the most
    // common elevation first, checking the *projected* column.
    const float h=estimate(grid,p,d,grid.pool);
    if(h>0.f || grid.levels==SurfaceGrid::Flat) return h;
    // Also try nearer and more distant terraces on a multi-level map.
    #pragma unroll 1
    for(int i=0;i<3;++i) {
        const int at=columnAt(grid,p+d*(i==0?.5f:i==1?6.f:20.f));
        if(at<0) continue;
        const float level=grid.columns[at].water;
        if(level==grid.pool) continue;
        const float delta=estimate(grid,p,d,level);
        if(delta>0.f) return delta;
    }
    return 0.f;
}

SG V axis(V sun) { return vec(sun.x,-sun.y,sun.z); }
SG float bandwidth() {
    if(params.camera[C_TIME]<0.f) return 0.f;
    const float swell=params.waves.count?params.camera[C_SWELL]*
            clampf(.32f+.165f*params.camera[C_SPEED],.2f,2.6f):1.f;
    return .055f*clampf(swell,.27f,3.f)+.056f*params.waves.rain;
}
// The host weather atlas is local to the camera. Captured geometry and
// scattered paths can extend farther at low elevations. In that case
// the surveyed elevation is still a useful proposal, even in fog far
// outside the grid. An in-bounds dry column does not qualify.
SG float distant(const SurfaceGrid& grid,V p,V d) {
    const float h=p.y-grid.pool;
    return h>.002f && h<160.f && columnAt(grid,p-d*(h/d.y))<0?h:0.f;
}

SG_OPTICAL float footprint(const SurfaceGrid&,V,V,float,float,int);
template<class Guide> SG void add(Guide& g,V p,V n,bool beyondMap=false,int survey=0) {
    const SurfaceGrid& grid=params.waves.surface;
    if(!grid.columns || grid.levels==SurfaceGrid::Dry || g.flat.y<=.02f) return;
    const V d=axis(g.flat);
    if(dot3(d,n)<-.12f) return;
    float h=depth(grid,p,d);
    if(h<=0.f && beyondMap) h=distant(grid,p,d);
    if(h<=0.f && survey) h=footprint(grid,p,g.flat,g.broad,bandwidth(),survey);
    if(h<=0.f) return;
    const float width=bandwidth();
    g.images|=Pool;
    g.narrow=g.broad+.5f*width*width;
    g.blend=h; // For an air-side guide this is height above the predicted plane.
}

// For each smooth solution near a crest, the outgoing direction and the
// map of the distant disk are independent of wavelength. A poor prediction
// or any occlusion leaves the other lobes in the mixture intact.
template<class Guide>
SG_OPTICAL float glint(sunlight::Disk& disk,const Guide& g,V p) {
    if(!(g.blend<6.f && g.narrow>g.broad && g.flat.y>.15f)) return 0.f;
    const Frame sky=frameOf(g.flat);
    return sunlight::project(disk,p,-g.blend,-axis(g.flat),g.flat,sky.t,sky.b,
                             sqrtf(2.f*g.broad),sunlight::mirrorEta,params.camera[C_TIME],
                             params.waves,0.f,params.waterMesh);
}

// For small surface slopes, reflection changes the direction by twice
// the slope in the incidence plane and twice cos(theta) times the
// slope across it. Map an elliptical GGX slope distribution onto the
// reflected hemisphere. Its tails cover high-frequency ripples.
// Along-wind RMS from the sum of squared modal slopes over wave
// bearings (see the independent integration in shore_reflection.cpp).
// The short-wave cutoff makes this grow more slowly than wind speed.
// This only sets the proposal. Actual normals come from the full field.
constexpr float acrossWind=.654f;
SG float alongWind(float speed) {
    const float p=logf(clampf(speed,1.f,28.f));
    return (.02454f+p*(.00662f+.000424f*p))*smooth01(.4f*speed);
}
struct Image { V d,t,b; float x,z,shear=0.f; };
template<class Guide> SG Image image(const Guide& g) {
    const V d=axis(g.flat);
    const float r=d.x*d.x+d.z*d.z;
    const V b=r>1.e-12f?vec(-d.z,0.f,d.x)*rsqrtf(r):vec(1,0,0);
    const float mu2=fmaxf(.0225f,d.y*d.y);
    if(params.waves.ocean.height && g.narrow>g.broad) {
        // The derivative of reflection scales along- and across-plane
        // slopes by 2 and 2*cos(theta). Rotate wind covariance into
        // that frame and factor it as a lower triangular matrix. Its
        // determinant x*z is independent of the shear. Widen by 25%
        // to cover a crest displaced from the surveyed plane.
        const float radius=2.5f*alongWind(params.camera[C_SPEED])*params.camera[C_SWELL];
        float s,c;
        sincosf(params.camera[C_WIND],&s,&c);
        const float l=b.z*c-b.x*s,t=b.x*c+b.z*s;
        const float swell=radius*radius,small=.056f*params.waves.rain;
        const float base=fmaxf(.0001f,small*small);
        constexpr float ratio=acrossWind*acrossWind;
        const float a=2.f*g.broad+base+swell*(l*l+ratio*t*t);
        const float z=2.f*g.broad+mu2*(base+swell*(t*t+ratio*l*l));
        const float u=sqrtf(mu2)*swell*l*t*(1.f-ratio);
        const float shear=u/a;
        return {d,cross3(b,d),b,sqrtf(a),sqrtf(fmaxf(1.e-9f,z-u*shear)),shear};
    }
    const float across=g.broad+(g.narrow-g.broad)*mu2;
    return {d,cross3(b,d),b,sqrtf(2.f*g.narrow),sqrtf(2.f*across)};
}
// A flat-water projection can miss a lake by many blocks even when
// an ordinary wave slope reflects the sun onto the receiver. Probe
// in the tangent frame used by sample(). Project the *directions*,
// not a fixed circle on the ground. The major axis becomes asymmetric
// at low elevations. These probes only decide whether to include the
// complete lobe in the mixture. No density is clipped at a shoreline.
SG_OPTICAL float footprint(const SurfaceGrid& grid,V p,V sun,float om,float width,int survey) {
    const float h=p.y-grid.pool;
    if(!(h>.002f && h<160.f)) return 0.f;
    struct Cone { V flat; float broad,narrow; };
    const auto a=image(Cone{sun,om,om+.5f*width*width});
    const V major=(a.t+a.b*a.shear)*(.8f*a.x);
    const V minor=a.b*(.8f*a.z);
    #pragma unroll 1
    for(int i=0;i<(survey==1?2:4);++i) {
        const V axis=i<2?major:minor;
        const V d=(i&1)?a.d+axis:a.d-axis;
        if(d.y<-.001f && estimate(grid,p,d,grid.pool)>0.f) return h;
    }
    return 0.f;
}
SG V sample(const Image& a,float u,float v) {
    const float r=sqrtf(u);
    float s,c;
    sincosf((2.f*PI)*v,&s,&c);
    const float x=a.x*r*c;
    const V span=a.t*x+a.b*(a.z*r*s+a.shear*x);
    return unit(a.d*sqrtf(1.f-u)+span);
}
SG float density(const Image& a,V w) {
    const float c=dot3(a.d,w);
    if(!(c>0.f)) return 0.f;
    const float along=dot3(a.t,w);
    const float x=along/a.x,z=(dot3(a.b,w)-a.shear*along)/a.z;
    const float q=c*c+x*x+z*z;
    return c/(PI*a.x*a.z*q*q);
}

#ifndef SPECTRALGI_PACKET
// Importance resampling for the independent camera walk. Predict the
// miss distance from the solar disc without tracing candidates. A false
// prediction only affects the allocation and its reciprocal correction.
template<class Guide> SG float score(const Image& a,const Guide& g,V p,V d) {
    if(d.y>=-.01f) return 0.f;
    V x=p-d*(g.blend/d.y);
    const auto& mesh=params.waterMesh;
    if(mesh.top) {
        const float height=p.y-sunlight::surface(mesh,x,p.y-g.blend).y;
        x=p-d*(height/d.y);
    }
    const V n=waterNormal(vec(0,1,0),x,params.camera[C_TIME],params.waves);
    const float ci=-dot3(n,d);
    if(!(ci>0.f)) return 0.f;
    const V q=d+n*(2.f*ci)-g.flat;
    const float v=1.f/fmaxf(1.f,dot3(q,q)/(2.f*g.broad));
    return v*v*v*filmFresnel(ci)/(density(a,d)+1.f);
}
// RGB reference uses eight candidates and more uniform draws. The
// spectral guide keeps its original sixteen-candidate distribution.
template<int count=16,class Guide>
SG_OPTICAL V resample(const Guide& g,V p,unsigned& seed,float& factor) {
    constexpr float floor=count==16?.125f:.32f;
    auto r=resampling::begin(count,floor,seed);
    const unsigned shift=unsigned(random01(seed)*16777216.f);
    const Image a=image(g);
    V best{};
    #pragma unroll 1
    for(int i=0;i<count;++i) {
        const V d=sample(a,resampling::stratum(shift,i,count),random01(seed));
        if(resampling::accept(r,score(a,g,p,d),i,random01(seed))) best=d;
    }
    factor=resampling::correction(r,count,floor);
    return best;
}
#endif
} // namespace shore
