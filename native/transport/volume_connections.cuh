#pragma once
// In namespace bidir. Shared-packet vertex connection only. Unlike merging,
// this integrates a segment with two distinct endpoints and no kernel.
// For a fixed camera vertex let F_i be connect() for medium photon i,
// including its original technique weight. The paired-light expectation
// equals E[sum F_i / N], N = emitted paths, NOT the number of stored
// vertices. Of L stored candidates draw M uniform indices. Weighting the
// selected term by L/(N M p_selected) gives the same conditional sum.
// A negligible, occluded or incompatible candidate contributes zero. It
// still counts towards M. No candidate changes a MIS or visibility PDF.
// Independent-packet BPT, MLT, PPM and CPU walks keep their original pairs.
namespace volumePairs {
SG bool member(const Vertex& v) {
    return v.caustic && !v.mergeable && v.water;
}
SG_OPTICAL unsigned uniformIndex(unsigned& seed,unsigned count) {
    // Rejection below the incomplete interval avoids both a float CDF's
    // resolution limit and a bias towards early entries in the list.
    for (;;) {
        const unsigned word=randomWord(seed);
        const unsigned lo=word*count;
        if (lo>=count || lo>=unsigned(-count)%count) return __umulhi(word,count);
    }
}
// The proposal is intentionally cheap. The two forward phase functions,
// power and inverse square are guidance only. The positive floor keeps
// support even if the proxy misses an active spectral lane.
SG float proxy(const State& st,const Hitinfo& hi,const Vertex& v,float power) {
    V dir=v.p-hi.p;
    const float d2=dot3(dir,dir);
    if (!(d2>=1e-10f)) return 0.f;     // same singular pair excluded by connect()
    dir=dir*rsqrtf(d2);
    const float a=phasePdf(hi.sc,-hi.sc.wo,dir);
    const float b=phasePdf(v.sc,-v.sc.wo,-dir);
    const float importance=sqrtf(fmaxf(0.f,power*a*b))/(d2+.25f);
    return fminf(1.f,fmaxf(1e-5f,importance));
}
// Return indices to the *same* connection loop as ordinary light vertices.
// A separate call to connect() clones a very large optixTrace continuation.
struct Batch {
    unsigned count, seed, choice;
    int extra;
    float scale;
    unsigned next() {
        return OFF.causticMedium[uniformIndex(seed,count)];
    }
    const Vertex& at() {
        const unsigned id=choice==~0u?next():choice;
        return static_cast<const Vertex*>(OFF.vertices)[id];
    }
};
SG_OPTICAL Batch sample(const State& st,const Hitinfo& hi,const Config& cfg) {
    Batch out{};
    out.count=min(*OFF.causticMediumCount,OFF.causticMediumCapacity);
    if (!out.count || !OFF.lightPaths) return out;
    out.seed=hash32(cfg.pairSeed ^ unsigned(st.len)*0x632be5abu ^ unsigned(st.band)*0x517cc1b7u);
    const int picks=OFF.volumeConnections;
    const unsigned m=unsigned(picks>0?picks:-picks);
    out.scale=float(out.count)/(float(OFF.lightPaths)*m);
    out.choice=~0u;
    if (picks<0) {
        out.extra=int(m);
        return out;
    }
    float mass=0.f,picked=0.f;
    for (unsigned j=0;j<m;++j) {
        const unsigned id=out.next();
        const Vertex& v=static_cast<const Vertex*>(OFF.vertices)[id];
        if (!member(v) || (OFF.maxDepth>0 && st.len+v.len>OFF.maxDepth+1)) continue;
        const SP power=st.beta*v.beta;
        if (spZero(power)) continue;
        const float score=proxy(st,hi,v,spMax(power));
        if (!(score>0.f)) continue;
        mass+=score;
        const float u=float(randomWord(out.seed))*2.3283064365386963e-10f;
        if (!picked || u*mass<score) {
            picked=score;
            out.choice=id;
        }
    }
    if (picked>0.f) {
        out.extra=1;
        out.scale*=mass/picked;
    }
    return out;
}
} // namespace volumePairs
