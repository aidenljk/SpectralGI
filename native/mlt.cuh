#pragma once
// Primary sample space MLT. Bootstrap, replay and mutation deliberately share ONE
// call to mltEvaluate. This avoids cloning both BDPT walks for each case, including
// their stack frames and constant tables. A bootstrap with no stored dimensions
// consumes exactly the same primary samples as the initial large step.
// Only one primary evaluation is live per chain. Store light vertices
// in a lane-major slab shared with photon storage. Launch indices survive
// shader reordering and bootstrap chunks never overlap on this stream.
struct LaunchVertices : bidir::Reservoir<bidir::LOCAL_VERTICES> {
    bidir::Vertex& slot(int i) const {
        return static_cast<bidir::Vertex*>(BI.vertices)[i*optixGetLaunchDimensions().x+optixGetLaunchIndex().x];
    }
    void vertex(const bidir::Vertex& x) {
        const int j=retain();
        if(j>=0) slot(j)=x;
    }
    const bidir::Vertex& at(int i) const { return slot(i); }
};

struct GpuPrimary {
    float* x; int* mod; float* bx; int* bmod;
    int dims, stride, iteration, lastLarge, index;
    bool large;
    bidir::Rng rng;

    float next() {
        const int slot=index++;
        if (slot>=dims) return rng.next(); // independent tail, including the entire bootstrap
        const int i=slot*stride;           // adjacent chains access adjacent values of a dimension
        float& v=x[i];
        int& m=mod[i];
        if (iteration==1) {
            m=1; v=rng.next();
            return v;                      // initial large step, always accepted
        }
        if (m<lastLarge) { v=rng.next(); m=lastLarge; }
        bx[i]=v; bmod[i]=m;
        if (large) v=rng.next();
        else {
            const float nrm=sqrtf(-2.f*logf(fmaxf(1.f-rng.next(),1e-12f)))*cosf(2.f*PI*rng.next());
            v+=nrm*.01f*sqrtf(float(iteration-m));
            v=wrapSample(v);
        }
        m=iteration;
        return v;
    }
    unsigned seed() { return hash32(unsigned(next()*4294967040.f)^0x5bd1e995u); }
    void start(bool l) { ++iteration; large=l; index=0; }
    void accept() { if (large) lastLarge=iteration; }
    void reject() {
        const int n=min(index,dims);
        for (int j=0;j<n;++j) {
            const int i=j*stride;
            x[i]=bx[i]; mod[i]=bmod[i];
        }
        --iteration;
    }
};

SG void splatList(const bidir::SplatList<bidir::MLT_SPLATS>& l,float weight,F4* image) {
    for (int k=0;k<l.n;++k) addFiltered(image,l.s[k].x,l.s[k].y,l.s[k].rgb*weight);
}
extern "C" __global__ void __raygen__mltSample() {
    const int c=BI.tileX+int(optixGetLaunchIndex().x);
    if (c>=BI.chains) return;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    using List=bidir::SplatList<bidir::MLT_SPLATS>;
    const bool bootstrap=BI.mutations==0;
    GpuPrimary ps{};
    float fc=-1.f;
    if (bootstrap) {
        ps.rng.s=hash32(BI.seed^unsigned(c)*0x85ebca6bu);
    } else {
        fc=BI.mltFc[c];
        ps.x=BI.mltX+c; ps.mod=BI.mltMod+c; ps.bx=BI.mltBackup+c; ps.bmod=BI.mltBackupMod+c;
        ps.dims=BI.mltDims; ps.stride=BI.chains;
        ps.iteration=BI.mltIter[c]; ps.lastLarge=BI.mltLastLarge[c];
        ps.rng.s=fc<0.f?BI.mltSeed[c]:BI.mltRng[c];
    }
    List prop;
#pragma unroll 1
    for (int k=fc<0.f?-1:0;k<BI.mutations;++k) {
        const bool initial=k<0;
        const bool large=initial || ps.rng.next()<BI.largeStep;
        ps.start(large);
        const float raw=bidir::mltEvaluate<LaunchVertices>(OptixTracer{},L,cam,ps,prop);
        if (bootstrap) { BI.mltF[c]=raw; return; }
        List& cur=static_cast<List*>(BI.mltCur)[c];
        const float fp=bidir::mltTarget(raw);
        if (initial) {
            fc=fp; cur.accept(prop); ps.accept();
            ps.rng.s=hash32(BI.seed*0x27d4eb2fu+unsigned(c));
            continue;
        }
        if ((prop.subsampled || prop.subsampledVertices) && BI.overflow) {
            atomicAdd(BI.overflow+2,unsigned(prop.subsampled));
            atomicAdd(BI.overflow+0,unsigned(prop.subsampledVertices));
        }
        if (large) {
            const float v=isfinite(fp)?fmaxf(fp,0.f):0.f;
            BI.mltLarge[3*c]+=v; BI.mltLarge[3*c+1]+=v*v; BI.mltLarge[3*c+2]+=1.f;
        }
        const float a=fc>0.f?fminf(1.f,fp/fc):1.f;
        F4* image=BI.image+size_t(c%BI.groups)*params.width*params.height;
        if (fp>0.f) splatList(prop,a/fp,image);
        if (fc>0.f) splatList(cur,(1.f-a)/fc,image);
        if (ps.rng.next()<a) { fc=fp; cur.accept(prop); ps.accept(); } else ps.reject();
    }
    BI.mltFc[c]=fc; BI.mltIter[c]=ps.iteration; BI.mltLastLarge[c]=ps.lastLarge; BI.mltRng[c]=ps.rng.s;
}

// Image = film area * b * splats / mutations; noise statistics from the independent chain groups (equal mutation
// counts) plus the relative variance of the shared normalisation b, published as the moments the queue expects.
extern "C" __global__ void __raygen__mltPublish() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x), pixels=params.width*params.height;
    if (!(BI.mltTotal>0.f)) return;
    const float scale=BI.filmArea*BI.mltB/BI.mltTotal, groupScale=scale*BI.groups;
    V est=gray(0.f), s1=gray(0.f), s2=gray(0.f);
    for (int g=0;g<BI.groups;++g) {
        const F4 v=BI.image[size_t(g)*pixels+at];
        const V c=finite3(vec(v.x,v.y,v.z));
        est=est+c*scale;
        const V e=c*groupScale;
        s1=s1+e; s2=s2+e*e;
    }
    // weight = mutations per pixel, the same unit as the CPU chains (GPU + CPU merge by sample count)
    const float wgt=fmaxf(1.f,BI.mltTotal/float(pixels));
    BI.sum[at]=F4{est.x*wgt,est.y*wgt,est.z*wgt,wgt};
    const float G=float(BI.groups);
    auto moment=[&](float a1,float a2,float mean) {
        const float v=fmaxf(0.f,a2/G-(a1/G)*(a1/G))/fmaxf(G-1.f,1.f)+mean*mean*BI.mltBRelVar;
        return G*(mean*mean+(G-1.f)*v);
    };
    BI.sumSq[at]=F4{moment(s1.x,s2.x,est.x),moment(s1.y,s2.y,est.y),moment(s1.z,s2.z,est.z),G};
}
