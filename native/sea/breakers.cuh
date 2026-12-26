#pragma once
// Wind-sea whitewater. Acceleration is evaluated on the incident surface,
// before the water-block freeboard limit. Each hit sees all three bands at
// the same world location. Never sum thresholded patches from separate bands.
namespace sea {
SG F4 blendAges(F4 a,F4 b,float t) {
    return {a.x+t*(b.x-a.x),a.y+t*(b.y-a.y),a.z+t*(b.z-a.z),a.w+t*(b.w-a.w)};
}
SG F4 ages(const F4* tile,float x,float z) {
    const int i=int(floorf(x)),j=int(floorf(z));
    const F4* a=tile+(j&(N-1))*N;
    const F4* b=tile+((j+1)&(N-1))*N;
    const int l=i&(N-1),r=(i+1)&(N-1);
    return blendAges(blendAges(a[l],a[r],x-i),blendAges(b[l],b[r],x-i),z-j);
}
SG F4 signal(V p,const WaveField& f,float open) {
    const Breakers& crest=f.ocean.crests;
    F4 sum{};
    #pragma unroll 1
    for(int band=0;band<BANDS;band++) {
        const float u=coordinate(p.x+f.driftX,f.cellX,period(band));
        const float v=coordinate(p.z+f.driftZ,f.cellZ,period(band));
        const F4 h=ages(crest.history+band*CELLS,u,v);
        const float scale=crest.scale*(1.f-shelter(band)*(1.f-open));
        sum.x+=scale*h.x; sum.y+=scale*h.y;
        sum.z+=scale*h.z; sum.w+=scale*h.w;
    }
    return sum;
}
SG float breaking(float a,float threshold) {
    return smooth01((a-threshold)*(1.f/.055f));
}
// The newest active crest masks older residual patches. Each age
// contributes its remaining area and a diffuse scale before water
// absorption. The extinction time here describes a sheltered wind sea.
struct WhiteWater { float area,base; };
// Under the equal-energy observer, exp(-sqrt(0.0103 a_water)).
// Also used to map colour edits back to the matching spectrum.
SG V foamColor() { return vec(.94573233f,.97783654f,.99321010f); }
SG WhiteWater combine(float falls,WhiteWater sea) {
    // Dense waterfall whitewater lies above residual wind foam.
    const float other=(1.f-falls)*sea.area;
    const float area=falls+other;
    return {area,(.55f*falls+sea.base*other)/fmaxf(area,1.e-12f)};
}

SG WhiteWater aged(F4 a,float threshold) {
    const float q0=breaking(a.x,threshold);
    const float q1=(1.f-q0)*.78f*breaking(a.y,threshold);
    const float q2=(1.f-q0-q1)*.44f*breaking(a.z,threshold);
    const float q3=(1.f-q0-q1-q2)*.18f*breaking(a.w,threshold);
    const float area=q0+q1+q2+q3;
    const float power=.36f*q0+.262f*q1+.190f*q2+.139f*q3;
    return {sat(area),power/fmaxf(area,1.e-12f)};
}

// Let creases collect froth while holes open in stretched films. Warp
// the smaller features in moving surface coordinates. Integer spatial
// frequencies keep the distortion continuous at the 64 m wrap.
SG float raft(float x,float z,float age,float heading) {
    float vz,vx;
    sincosf(heading,&vz,&vx);
    const float a=cascade::noise(3.f*x,3.f*z)-.5f;
    const float b=cascade::noise(4.f*x+17.f,4.f*z+37.f)-.5f;
    const float u=x+.21f*a*vx-.071f*b*vz;
    const float v=z+.21f*a*vz+.071f*b*vx;
    const float c=cascade::noise(7.f*u,7.f*v)-.5f;
    const float d=cascade::noise(19.f*u+4.f*c,19.f*v-3.f*c)-.5f;
    const float pore=cascade::noise(67.f*u+3.f*d,67.f*v-4.f*d)-.5f;
    const float contour=fabsf(c+.24f*d+.045f*pore);
    const float pocket=.4f*a+.85f*b+.45f*d+.32f*pore;
    const float lace=1.f-smooth01((contour-.023f)*8.f);
    const float fill=smooth01(.69f-.51f*age+pocket*2.65f);
    const float grain=cascade::noise(139.f*x+1.8f*pore,139.f*z+1.4f*d)-.5f;
    const float bubbles=smooth01(.89f+.68f*d+.96f*pore+.8f*grain);
    const float skin=fill*(.38f+.62f*bubbles);
    return skin+(.72f+.28f*bubbles-skin)*lace;
}
SG_OPTICAL WhiteWater windFoam(V p,V face,const WaveField& f) {
    const Breakers& crest=f.ocean.crests;
    if(!crest.history || fabsf(face.y)<.65f) return {};
    const int index=columnAt(f.surface,p);
    if(index>=0) {
        const SurfaceColumn column=f.surface.columns[index];
        if(column.fetch<=0.f || fabsf(column.water-p.y)>.65f) return {};
    }
    const float open=exposure(f.surface,p).value;
    const auto patch=aged(signal(p,f,open),crest.threshold);
    if(!(patch.area>0.f)) return {};
    const float x=local(p.x+f.driftX,f.cellX,64)-crest.offsetX;
    const float z=local(p.z+f.driftZ,f.cellZ,64)-crest.offsetZ;
    const float age=sat((.36f-patch.base)*(1.f/.221f));
    const float film=raft(x,z,age,crest.heading);
    return {sat(crest.strength*patch.area*film),patch.base};
}

// The wind sea, waterfalls and moving hull all resolve to the same
// diffuse / dielectric area mixture. Test once at each water hit.
SG bool aerated(const WaveField& f) {
    return f.falls.offset || f.ocean.crests.history || f.aeration;
}
SG_OPTICAL WhiteWater hullFoam(V p,const WaveField& f) {
    const auto& tile=f.impulses[f.wakes];
    if(fabsf(p.y-tile.level)>.62f) return {};
    const float u=p.x-tile.left,v=p.z-tile.top;
    const float x=u*HULL_RATE-.5f,z=v*HULL_RATE-.5f;
    if(x<0.f || x>=RIPPLE_N-1 || z<0.f || z>=RIPPLE_N-1) return {};
    if(!(tile.wet[int(v)]&(1u<<int(u)))) return {};
    const int ix=int(x),iz=int(z);
    const F4* m=f.aeration+iz*RIPPLE_N+ix;
    const F4 w=blendAges(blendAges(m[0],m[1],x-ix),
                         blendAges(m[RIPPLE_N],m[RIPPLE_N+1],x-ix),z-iz);
    if(w.x<=.002f) return {};
    const float inv=1.f/w.x;
    const float age=sat(.68f*w.y*inv);
    const float dx=w.z*inv,dz=w.w*inv;
    const float a=local(p.x+f.driftX,f.cellX,64)-dx;
    const float b=local(p.z+f.driftZ,f.cellZ,64)-dz;
    const float pocket=cascade::noise(5.f*a+1.7f*age,5.f*b-2.2f*age);
    const float detail=raft(a,b,age,0.f);
    const float group=.32f+1.23f*smooth01((pocket-.21f)*1.8f);
    // An independent coverage event. Thin areas expose the undisturbed
    // water BSDF and participate in the same shadow / connection tests.
    const float area=(1.f-expf(-w.x*group))*detail;
    return {sat(area),.47f-.30f*age};
}
SG_OPTICAL WhiteWater whiteWater(V p,V face,const WaveField& f) {
    const auto sea=windFoam(p,face,f);
    if(!f.aeration || fabsf(face.y)<.65f) return sea;
    const auto hull=hullFoam(p,f);
    if(!(hull.area>0.f)) return sea;
    const float other=(1.f-hull.area)*sea.area;
    const float area=hull.area+other;
    return {area,(hull.area*hull.base+other*sea.base)/area};
}

#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
// Fit a soft onset to area coverage over open water at unit swell. See
// docs/water.md for calibration, reference sea states and limitations.
inline float onset(float speed) {
    constexpr float knots[][2]={{3.87f,.19f},{4.5f,.1674f},{5.f,.151f},{6.f,.1409f},
        {7.f,.1331f},{8.3f,.1242f},{10.f,.1154f},{12.f,.1063f},{14.f,.097f},
        {16.f,.0885f},{18.f,.0831f},{22.f,.0798f},{28.f,.0806f}};
    for(unsigned i=1;i<sizeof(knots)/sizeof(*knots);++i) {
        const auto& a=knots[i-1];
        const auto& b=knots[i];
        if(speed<=b[0]) return a[1]+(b[1]-a[1])*sat((speed-a[0])/(b[0]-a[0]));
    }
    return knots[sizeof(knots)/sizeof(*knots)-1][1];
}
inline Breakers breakers(const F4* history,Wind wind,float strength,double dx,double dz) {
    if(!history || !(wind.speed>3.87f && wind.scale>0.f && strength>0.f)) return {};
    // Limit coverage growth in exaggerated sea states. A 3x art direction
    // slider should leave uncovered water between the crests.
    const float gain=1.f/(1.f+.8f*std::max(0.f,wind.scale-1.f));
    const float amount=strength*smooth01((wind.speed-3.87f)*1.6f);
    return {history,onset(wind.speed),amount,gain,
            float(std::fmod(dx*DRIFT,64.)),float(std::fmod(dz*DRIFT,64.)),
            std::atan2(wind.z,wind.x)};
}
#endif
} // namespace sea
