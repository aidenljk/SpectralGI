#pragma once
#include "snow_optics.cuh"

namespace snowFilm {
// A single transport step for loose powder on a ledge. A fraction
// travels along each wind axis. Equal-height neighbours exchange it,
// rises stop it and a drop carries it off the receiver. At the survey
// boundary use no flux. The two wind fractions sum to at most 0.32.
SG float flux(const SurfaceGrid& g,int x,int z,int dx,int dz,float h) {
    const int ax=x-dx,az=z-dz,bx=x+dx,bz=z+dz;
    const bool receives=unsigned(ax)<unsigned(g.width) && unsigned(az)<unsigned(g.height)
            && fabsf(g.columns[az*g.width+ax].roof-h)<.075f;
    const bool sends=unsigned(bx)<unsigned(g.width) && unsigned(bz)<unsigned(g.height)
            && g.columns[bz*g.width+bx].roof<h+.075f;
    return float(receives)-float(sends);
}
SG V windFractions(float speed,float angle) {
    if(!(speed>0.f)) return {};
    float s,c;
    sincosf(angle,&s,&c);
    const float gain=.32f*sat(speed/12.f)/(fabsf(c)+fabsf(s));
    return vec(c*gain,0.f,s*gain);
}
SG float drift(const SurfaceGrid& g,int x,int z,float h,V flow) {
    if(flow.x==0.f && flow.z==0.f) return 1.f;
    const float dx=flux(g,x,z,flow.x<0.f?-1:1,0,h),dz=flux(g,x,z,0,flow.z<0.f?-1:1,h);
    return 1.f+fabsf(flow.x)*dx+fabsf(flow.z)*dz;
}

// Extend the deposit only from exposed neighbours at the height of
// the receiver. A short step, a drop or a missing column ends the
// footprint. A high eave is a zero sample in the same footprint.
SG float adjacent(const SurfaceGrid& g,int x,int z,float y,float center,V flow) {
    if(unsigned(x)>=unsigned(g.width) || unsigned(z)>=unsigned(g.height)) return center;
    const float h=g.columns[z*g.width+x].roof;
    if(h-y>1.25f) return 0.f;
    return fabsf(h-y)<.075f?drift(g,x,z,h,flow):center;
}
SG float deposit(const SurfaceGrid& g,V p,int cell,V flow,float pattern,bool leaf) {
    const float h=g.columns[cell].roof;
    const bool open=h<=p.y+.075f;
    if(!open && (leaf || h-p.y<=1.25f)) return 0.f;
    if(open && h<p.y-.075f) return 1.f;
    const int x=cell%g.width,z=cell/g.width;
    const float center=open?drift(g,x,z,h,flow):0.f;
    if(leaf) return center;
    const float u=p.x-g.x-x-.5f,v=p.z-g.z-z-.5f;
    const int i=x+(u<0?-1:1),j=z+(v<0?-1:1);
    const float radius=.15f+.16f*pattern;
    const float a=.5f*smooth01(1.f-(.5f-fabsf(u))/(radius+.5f*fabsf(flow.x)));
    const float b=.5f*smooth01(1.f-(.5f-fabsf(v))/(radius+.5f*fabsf(flow.z)));
    if(a+b==0.f) return center;
    const float side=a>0.f?adjacent(g,i,z,p.y,center,flow):center;
    const float across=b>0.f?adjacent(g,x,j,p.y,center,flow):center;
    const float corner=a*b>0.f?adjacent(g,i,j,p.y,center,flow):center;
    return (1.f-b)*(center+a*(side-center))+b*(across+a*(corner-across));
}

// A second orientation breaks up the lattice at close range. The
// integer rotation and the grid mask retain the 1024-block period.
// Apply the transpose Jacobian to the gradient, in metres.
SG V crystals(const WaveField& f,V p) {
    const float x=p.x+f.driftX+float(f.cellX&1023);
    const float z=p.z+f.driftZ+float(f.cellZ&1023);
    V a;
    wet::lattice((4.f*x+3.f*z)*8.f+137.f,(4.f*z-3.f*x)*8.f+59.f,8,&a);
    return vec(4.f*a.x-3.f*a.z,0.f,3.f*a.x+4.f*a.z);
}

// Coordinate-stable coverage. The fine component contributes a normal
// from its analytic derivative, with no additional ray or geometry.
SG_OPTICAL void apply(Surface& s,float u,float v) {
    const WaveField& f=params.waves;
    const float t=s.layer.transmission();
    if(s.ng.y<=.58f || s.metal || (t>0.f && !s.leaf)) return;
    const V p=s.point;
    const int cell=columnAt(f.surface,p);
    if(cell<0) return;
    const float gap=f.surface.columns[cell].roof-p.y;
    if(gap>.075f && (gap<=1.25f || s.leaf)) return;
    const float cold=f.climate?f.climate->weight(climate::Snow,p.x,p.y,p.z):1.f;
    if(!(cold>0.f)) return;
    const float slope=smooth01((s.ng.y-.58f)/.38f);
    const float supply=params.camera[C_SNOW],radius=params.camera[C_GRAIN_RADIUS];
    V a,b,c;
    const float mid=wet::patch(f,p,4,&b);
    const V flow=windFractions(params.camera[C_SPEED],params.camera[C_WIND]);
    const float wind=deposit(f.surface,p,cell,flow,mid,s.leaf);
    if(!(wind>0.f)) return;
    const float low=wet::patch(f,p,1,&a);
    const float fine=wet::patch(f,p,16,&c);
    const float patches=.95f*(low-.5f)+.55f*(mid-.5f)+.25f*(fine-.5f);
    float mass=clampf(supply*wind*slope*cold*(1.f+patches),0.f,8.f);
    if(s.leaf) {
        // The uppermost spray intercepts snow in clumps. A steeper
        // individual leaf sheds loose grains, even on a horizontal face.
        const float load=cold*supply;
        const float threshold=.51f-.245f*(load/(load+1.f));
        const float patch=.55f*low+.34f*mid+.11f*fine;
        const float catchment=smooth01((patch-threshold)*4.2f);
        const float support=smooth01((fabsf(s.ns.y)-.22f)*1.65f);
        mass=fminf(8.f,1.22f*mass*catchment*support);
    }
    float roughness=.78f,relief=1.f;
    if(graphics::active(params.shaders,graphics::Snow)) {
        auto in=graphics::materialInputs(s,u,v);
        in.tag=float(s.tag);
        in.value=vec(mass,roughness,relief);
        in.source=vec(supply,radius,cold);
        const V t=graphics::evaluate(params.shaders,graphics::Snow,in);
        mass=clampf(t.x,0.f,8.f);
        roughness=clampf(t.y,.15f,1.f);
        relief=clampf(t.z,0.f,4.f);
    }
    if(!(mass>0.f)) return;
    const SurfaceLayer film=snowLayer(scattering(mass,radius),t);
    // Match the encoded thickness for both the proxy and its inverse.
    const float S=film.snow();
    // Ballistic light can still see the fibres before two crossings
    // become unlikely. Retain the authored lobe on very thin patches.
    const float coverage=-expm1f(-2.f*S/(.75f*(1.f-Asymmetry)));
    const float fade=1.f-coverage;
    const V slopeField=(a*.95f+b*.75f+c*.38f)*.021f+crystals(f,p)*.0021f;
    const float depth=fminf(1.35f,mass);
    const V n=unit(s.ng-slopeField*(relief*depth));
    s.ns=unit(mix3(s.ns,n,coverage));
    s.coat=static_cast<unsigned char>(s.coat*fade+.5f);
    s.alpha+=(roughness*roughness-s.alpha)*coverage;
    const float iceIndex=ice(550.f).index;
    const float r=(iceIndex-1.f)/(iceIndex+1.f);
    s.f0=mix3(s.f0,gray(r*r),coverage);
    s.albedo=vec(proxy(s.albedo.x,S,t),proxy(s.albedo.y,S,t),proxy(s.albedo.z,S,t));
    if(coverage<.995f && (s.layer.sheen()>0.f || s.layer.grain())) {
        if(s.layer.grain()) s.layer=wood::pack(octDecode<8>(unsigned(-s.layer.share)),
                                             unsigned(255.f*wood::share(s.layer)*fade+.5f));
        else s.layer.share*=fade;
    } else s.layer=film;
}
} // namespace snowFilm
