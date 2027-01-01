#pragma once
// Path guiding for the Adaptive integrator (offline, GPU). Two directional distributions per spatial cell:
//  - radiance guide (C): where light arrives from, trained from the light-subpath vertices of earlier iterations
//    (photons: direction to the previous light vertex, weight = carried flux);
//  - importance guide (L): where importance arrives from, trained from camera-path vertices (importons: direction
//    to the previous camera vertex, weight = carried importance).
// Camera paths sample directions from the defensive mixture  a p_bsdf + (1-a) p_C,  light paths from
// a p_bsdf + (1-a) p_L. Unbiasedness rests on three rules:
//  1. the tables are frozen while an iteration runs (training data goes to separate sums, the tables are rebuilt
//     between iterations), so every iteration is an ordinary importance-sampling estimator with a fixed pdf;
//  2. every pdf that enters an estimate or an MIS weight is the full mixture, evaluated by one deterministic
//     function of the vertex (its cell is looked up once and stored in the Scatter) and the direction, for the
//     forward and the reverse direction alike (camera-type sampling uses C, light-type sampling uses L);
//  3. the mixture is defensive: a >= .5 wherever a cell is guided (the BSDF alone where it is not) and the guide
//     keeps a uniform floor, so p > 0 wherever the BSDF pdf is > 0 - paths no earlier iteration has found
//     (rare caustics, a lamp switched on behind a wall) keep their full support.
// The guides are wavelength independent (one pdf for the whole hero packet), never applied at delta events
// (refraction, mirror reflection, dispersion), and the BSDF value / adjoint factors stay per wavelength, so the
// spectral estimators (hero wavelength pdfs, dispersion, transport mode) are unchanged.
// Directions: 8 bands of equal area (uniform in y) x 8 azimuth bins. Cells: hashed cubes whose size grows with the
// distance to the camera (.5 blocks near it, doubling every octave of distance beyond 16 blocks, up to 64).
// (GUIDE_BINS, GUIDE_STRIDE, GUIDE_DISC, GUIDE_FLOOR, GUIDE_MIN_RECORDS: shared.h)

SG int guideBin(V d) {
    const int band=min(7,max(0,int((d.y*.5f+.5f)*8.f)));
    const int az=min(7,max(0,int((atan2f(d.z,d.x)*(1.f/(2.f*PI))+.5f)*8.f)));
    return band*8+az;
}
SG V guideDirection(int bin,float u1,float u2) {
    const int band=bin>>3, az=bin&7;
    const float y=fminf(1.f,fmaxf(-1.f,-1.f+2.f*(float(band)+u1)*.125f));
    const float phi=(-.5f+(float(az)+u2)*.125f)*2.f*PI, r=sqrtf(fmaxf(0.f,1.f-y*y));
    return vec(r*cosf(phi),y,r*sinf(phi));
}
SG float guideCellSize(V p,int& level) {
    const V rel=p-cameraOrigin();
    const float d=sqrtf(dot3(rel,rel));
    level=d<16.f?-1:min(6,int(floorf(log2f(d*(1.f/16.f)))));
    return exp2f(float(level));
}
SG unsigned guideKey(V p,float& size) {
    int level; size=guideCellSize(p,level);
    const float inv=1.f/size;
    // With the grid on integer planes, the *whole* support of a floor
    // or wall can lie on a cell boundary. Independent intersections of
    // that face then choose different proposals for reciprocal MIS.
    // Shift all lookups and training records together. One third keeps
    // the cuts off dyadic voxel coordinates at each power-of-two level.
    constexpr float phase=1.f/3.f;
    const int x=int(floorf(p.x*inv+phase)), y=int(floorf(p.y*inv+phase)), z=int(floorf(p.z*inv+phase));
    const unsigned k=hash32(unsigned(x)*73856093u^hash32(unsigned(y)*19349663u^hash32(unsigned(z)*83492791u+unsigned(level+2))));
    return k|1u;
}
// Slot of the cell around p, or -1 (lookup only). Slots are never freed and keys are inserted by linear probing,
// so a cell that existed when the tables were built is always found; a cell inserted during this iteration may or
// may not be found, and both answers mean the same pdf (its tables are unbuilt: a = 1).
SG int guideFind(V p) {
    if (!OFF.guide || !OFF.guideKeys) return -1;
    float size; const unsigned k=guideKey(p,size);
    unsigned s=hash32(k)&OFF.guideMask;
    for (int probe=0;probe<16;++probe) {
        const unsigned key=OFF.guideKeys[s];
        if (key==k) return int(s);
        if (key==0u) return -1;
        s=(s+1u)&OFF.guideMask;
    }
    return -1;
}
// BSDF share of the mixture at a vertex (a function of the vertex alone). Near-mirror lobes keep the BSDF.
SG float guideMixture(const Scatter& v,bool camera) {
    if (!OFF.guide || v.cell<0) return 1.f;
    if (!v.medium && v.bsdf.alpha<.01f) return 1.f;
    return (camera?OFF.guideAlphaC:OFF.guideAlphaL)[v.cell];
}
SG float guidePdfAt(int cell,V d,bool camera) {
    return (camera?OFF.guideProbC:OFF.guideProbL)[size_t(cell)*GUIDE_BINS+guideBin(d)]*(float(GUIDE_BINS)/(4.f*PI));
}
// Full mixture pdf of sampling `to` at v, given the BSDF (or phase function) pdf pb of that direction.
SG float guideMix(float pb,const Scatter& v,V to,bool camera) {
    const float a=guideMixture(v,camera);
    if (a>=1.f) return pb;
    return a*pb+(1.f-a)*guidePdfAt(v.cell,to,camera);
}
// Direction from the guide part of the mixture (the caller chose it with probability 1 - a).
template<class R> SG bool guideSample(const Scatter& v,bool camera,R& rng,V& wi) {
    const float* p=(camera?OFF.guideProbC:OFF.guideProbL)+size_t(v.cell)*GUIDE_BINS;
    const float u=rng.next();
    float acc=0.f; int bin=GUIDE_BINS-1;
    for (int i=0;i<GUIDE_BINS;++i) { acc+=p[i]; if (u<acc) { bin=i; break; } }
    wi=guideDirection(bin,rng.next(),rng.next());
    return true;
}
SG float guideWeight(const SP& b) {
    float s=0.f; for (int i=0;i<NW;++i) s+=fmaxf(b.v[i],0.f);
    s*=1.f/float(NW);
    return isfinite(s)?s:0.f;
}

// ---- sun disc emission (light paths of the sun start on a disc perpendicular to the sampled sun direction)
// Disc coordinates of the point a light ray along -toSun through p would start from (units of the disc radius).
SG void sunDiscCoords(V p,V toSun,V center,float radius,float& dx,float& dy) {
    const Frame f=frameOf(toSun); const V rel=p-center;
    dx=dot3(rel,f.t)/radius; dy=dot3(rel,f.b)/radius;
}
// Area density (per unit disc area in world units) of the sun's light-path origin: uniform, or with the guide the
// mixture  discAlpha / (pi R^2) + (1-discAlpha) P(bin) / binArea  (points outside the disc: density 0).
SG float sunDiscDensity(float dx,float dy,float radius) {
    const float uniform=1.f/(PI*radius*radius);
    if (!OFF.guide || !OFF.discProb || OFF.discAlpha>=1.f) return uniform;
    if (dx*dx+dy*dy>1.f) return 0.f;
    const int ix=min(GUIDE_DISC-1,max(0,int((dx*.5f+.5f)*GUIDE_DISC))), iy=min(GUIDE_DISC-1,max(0,int((dy*.5f+.5f)*GUIDE_DISC)));
    const int b=iy*GUIDE_DISC+ix;
    const float P=OFF.discProb[b]-(b?OFF.discProb[b-1]:0.f);
    const float binArea=(2.f*radius/GUIDE_DISC)*(2.f*radius/GUIDE_DISC);
    return OFF.discAlpha*uniform+(1.f-OFF.discAlpha)*P/binArea;
}
SG int sunDiscBin(float dx,float dy) {
    const int ix=min(GUIDE_DISC-1,max(0,int((dx*.5f+.5f)*GUIDE_DISC))), iy=min(GUIDE_DISC-1,max(0,int((dy*.5f+.5f)*GUIDE_DISC)));
    return iy*GUIDE_DISC+ix;
}

#ifdef SPECTRALGI_OPTIX
SG int guideInsert(V p) {
    float size; const unsigned k=guideKey(p,size);
    unsigned s=hash32(k)&OFF.guideMask;
    for (int probe=0;probe<16;++probe) {
        const unsigned prev=atomicCAS(OFF.guideKeys+s,0u,k);
        if (prev==0u) {
            if(OFF.guideAccC) OFF.guideAccC[size_t(s)*GUIDE_STRIDE+65]=size;
            return int(s);
        }
        if (prev==k) return int(s);
        s=(s+1u)&OFF.guideMask;
    }
    return -1;
}
// Training record arriving at p from direction d: GUIDE_PHOTON (flux of a light-subpath vertex), GUIDE_IMPORTON
// (importance of a camera vertex), GUIDE_RADIANCE (a path tracer's incident radiance / pdf). Photons and path-traced
// estimates have different units, so they are summed apart and merged as normalised distributions (guideBuild).
SG void guideRecord(V p,V d,float w,int kind) {
    if (!OFF.guideTrain || !(w>0.f) || !isfinite(w)) return;
    const int s=guideInsert(p);
    if (s<0) return;
    if (kind==GUIDE_IMPORTANCE) { atomicAdd(OFF.guideAccL+size_t(s)*GUIDE_STRIDE+65,w); return; }   // importance total only
    float* acc=(kind==GUIDE_PHOTON?OFF.guideAccC:kind==GUIDE_IMPORTON?OFF.guideAccL:OFF.guideAccP)+size_t(s)*GUIDE_STRIDE;
    atomicAdd(acc+guideBin(d),w); atomicAdd(acc+64,1.f);
}
SG void discRecord(int bin,float score) {
    if (OFF.guideTrain && OFF.discAcc && bin>=0 && score>0.f && isfinite(score)) atomicAdd(OFF.discAcc+bin,score);
}
#else
inline void guideRecord(V,V,float,int) {}
inline void discRecord(int,float) {}
#endif
