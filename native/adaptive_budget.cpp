// Joint allocation of PT samples, bidirectional tiles and shared light paths.
#include "renderer.h"

namespace sgi {

void Renderer::adaptiveDecide() {
    AdaptiveState& A=adaptive;
    const int T=A.tilesX*A.tilesY;
    launchOffline(OTileStats,unsigned(T),1);
    std::vector<float> s(size_t(T)*ADAPT_STATS);
    CU(cuMemcpyDtoHAsync(s.data(),gTileStats.get(),s.size()*4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
    if (offline.reconPilot) {
        double loss[2]{};
        for(int t=0;t<T;t++) for(int i=0;i<2;i++) loss[i]+=s[ADAPT_STATS*size_t(t)+16+i];
        const int choice=A.reconPilot.decide(loss[0],loss[1]);
        if(choice>=0) {
            A.reconOff=choice==0;
            A.reconTiles=choice?T:0;
            A.cPT=A.reconPilot.cost[choice];
        }
    }
    {   // relMSE weights of the guide training: 1 / tile brightness, floored at 5% of the mean tile brightness
        double mean=0; int n=0;
        for (int t=0;t<T;++t) { const float m=s[ADAPT_STATS*size_t(t)+4]; if (m>0.f && std::isfinite(m)) { mean+=m; ++n; } }
        mean=n?mean/n:0.0;
        std::vector<float> rel(size_t(T),1.f);
        if (mean>0) for (int t=0;t<T;++t) {
            const double m=s[ADAPT_STATS*size_t(t)+4];
            rel[size_t(t)]=float(mean/std::max(std::isfinite(m)?m:0.0,.05*mean));   // relative to the mean (O(1) values)
        }
        upload(gTileRel,rel.data(),rel.size()*4);
    }
    if (!(A.cPT>0) || !(A.cBD>0)) return;
    // ---- Joint allocation (v3). Per iteration the image's error is R = sum over tiles of R_t (relative MSE of one
    // iteration estimate, summed over the tile's pixels) and its cost C = fixed overhead + sum of tile costs; at a fixed
    // render time the error is ~ R C. A tile's choice changes R C by about C dR + R dC, so each tile takes the option with
    // the smaller R_t / R + c_t / C, and the path tracer's samples per iteration minimise V_Z + V_e / k against
    // k x (sample cost): k = sqrt(V_e C / (R c_sample)) - the shared part V_Z of its variance (the iteration's
    // wavelengths, photons, splats) is not reduced by more samples, the fixed costs are amortised by them. One rule for
    // every mix of tiles (the old k rule switched between two formulas at 10% bidirectional tiles and jumped there).
    // The light pass is a per-iteration cost of N light paths (caustic-only rate) and the photon estimators' share of
    // the path tracer's shared variance is A / N (per tile, measured: __raygen__tileStats [15], N in units of 65536):
    // N is chosen with the tiles, minimising the same (sum R)(C) (v4; before, one light path per merging pixel - the
    // pass took ~5% of an iteration and doubling it cut the relMSE of a sunlit sea by a third).
    const double fullExtra=A.msFullPass>0?std::max(0.0,A.msFullPass-(A.caustics?A.cCausticPath*A.fullPaths:0.0)):0.0;
    static const bool lightFixed=hostOption::integer("SPECTRALGI_LIGHT_FIXED",0)!=0;
    const bool chooseN=A.caustics && A.cCausticPath>0 && A.invNCount>0 && !lightFixed;
    const double cUnit=A.cCausticPath*65536.0;                       // ms per 65536 light paths
    const double invN=A.invNCount>0?A.invNSum/A.invNCount:1.0;       // mean 65536 / N of the measured iterations
    const double pathFloor=double(adaptiveLightFloor(size_t(offlineW)*offlineH,A.caustics));
    double Nsel=(A.lightPaths>0?A.lightPaths:pathFloor)/65536.0;
    struct Model { bool ptOk, bdOk, valid; double VZ, Ve, RBD, P, Aph; };
    std::vector<Model> md(static_cast<size_t>(T));
    for (int t=0;t<T;++t) {
        const float* v=s.data()+ADAPT_STATS*size_t(t);
        Model& m=md[size_t(t)];
        m.P=std::max(1.0,double(v[14]));
        const double relPT=v[0], relBD=v[1], nPT=v[2], nBD=v[3];
        // at least 4 measured iterations per pixel in BOTH modes: with 1-2 (a warm-started frame's first measuring
        // iterations) the mean test below fired at random and flipped hundreds of tiles back and forth
        m.valid=nPT>=4 && nBD>=4 && relPT>=0 && relBD>=0 && std::isfinite(relPT) && std::isfinite(relBD);
        const double iters=A.ptIters[size_t(t)], invK=iters>0?A.ptInvK[size_t(t)]/iters:1.0;
        // per-sample (within-iteration) and shared parts of the path tracer's iteration variance
        m.Ve=v[12]>0 && std::isfinite(v[12])?double(v[12]):std::max(0.0,relPT)/std::max(1e-6,invK);
        m.VZ=std::max(0.0,relPT-m.Ve*invK);
        // the photon part of the shared variance (A / N), the rest (wavelengths, ...) does not depend on N
        m.Aph=chooseN && std::isfinite(v[15])?std::min(double(v[15]),m.VZ/invN):0.0;
        m.VZ=std::max(0.0,m.VZ-m.Aph*invN);
        m.RBD=std::max(0.0,relBD);
        m.ptOk=m.bdOk=true;
        if (!m.valid) continue;
        // Means must agree within their errors (standard errors from the spread of per-iteration TILE means: pixels
        // of a tile share wavelengths and photons); the mode significantly darker (z > 3) is missing rare large
        // contributions, so its variance is not to be trusted: it is out for this decision ...
        const double z=(double(v[6])-v[5])/std::sqrt(std::max(1e-30,double(v[7])+v[8]));
        // ... by more than 5% (a merging radius blurs light by a few percent, which is not missing light)
        const double gap=std::abs(double(v[6])-v[5]), scale=.05*std::max<double>(std::max(v[5],v[6]),1e-12);
        // "Path tracing darker" is evidence of missing light only against an unbiased bidirectional mode (the unbiased
        // setting's BPT-style tiles) or while the PT tiles merge no caustic photons. With merging, bidirectional tiles are
        // VCM, whose blur brightens dark tiles next to bright caustics, and the PT tiles own the caustic paths through
        // their photon estimators: 240 s references (forced PT / BPT / VCM, cherry grove + aquarium, 2026-12-04) put the
        // truth at the PT tile mean in all 8 tiles the test had flagged (VCM up to +33%), and each flagged tile cost a
        // full VCM light pass per iteration (image error +5%).
        const bool ptDarkTest=!(offline.adaptiveMerging==1 && A.caustics);
        if (z>3 && gap>scale) { if (ptDarkTest) m.ptOk=false; }
        else if (z<-3 && gap>scale) m.bdOk=false;
        // (v[9], v[10]: dominance of the largest sample in the second moment; measured, not used: it also flagged the
        // moderately heavy-tailed indirect light of a sunlit room, where path tracing is the best choice)
        // caustics: more than 10% of the tile's light merged from photons that passed a specular event since they were
        // emitted, while the PT tiles do not merge caustic photons themselves (none found): the path tracer reaches
        // that light only by hitting a small source through the specular chain (heavy tails few samples do not show)
        if (offline.adaptiveMerging==1 && v[11]>.1f && !A.caustics) m.ptOk=false;
        // path tracing has to prove itself with at least 16 samples per pixel (its heavy tails hide in few samples)
        if (v[13]<16) m.ptOk=m.ptOk && A.mode[size_t(t)]==0;
    }
    static const bool debugModel=std::getenv("SPECTRALGI_ADAPT_DEBUG")!=nullptr;
    if (debugModel) {
        double sVZ=0, sVe=0, sA=0, sBD=0, sRel=0; int nv=0, nOkPT=0, nOkBD=0;
        for (int t=0;t<T;++t) {
            const Model& m=md[size_t(t)]; const float* v=s.data()+ADAPT_STATS*size_t(t);
            sVZ+=m.VZ; sVe+=m.Ve; sA+=m.Aph; sBD+=m.RBD; sRel+=v[0]; nv+=m.valid; nOkPT+=m.ptOk; nOkBD+=m.bdOk;
        }
        std::fprintf(stderr,"[SpectralGI] adaptive model: sum relPT %.4g = VZ %.4g + Ve/k (Ve %.4g) + photon A %.4g / N; sum RBD %.4g; valid %d, PT ok %d, BD ok %d; cPT %.4g us, cBD %.4g us, overhead %.3g ms\n",
                     sRel,sVZ,sVe,sA,sBD,nv,nOkPT,nOkBD,A.cPT*1e3,A.cBD*1e3,A.cOverhead);
    }
    std::vector<unsigned char> mode=A.mode; std::vector<double> kk(static_cast<size_t>(T),1.0);
    for (int t=0;t<T;++t) kk[size_t(t)]=std::max(1,int(A.k[size_t(t)]));
    auto ptVar=[&](int t,double k) { return md[size_t(t)].VZ+md[size_t(t)].Aph/Nsel+md[size_t(t)].Ve/k; };
    const double lightFallback=A.caustics && !chooseN?A.cCausticPath:0.0;   // per PT pixel while N is not chosen
    auto ptCost=[&](int t,double k) { return md[size_t(t)].P*(k*A.cPT+lightFallback); };
    int toBD=0, toPT=0;
    for (int round=0;round<4;++round) {
        double pixelsBD=0; int nPT=0;
        for (int t=0;t<T;++t) { if (mode[size_t(t)]) pixelsBD+=md[size_t(t)].P; else ++nPT; }
        // bidirectional cost per pixel with the full light pass's FIXED extra cost (over a caustic-only pass) shared by
        // the bidirectional tiles there are: a handful of them must pay for a whole VCM light pass every iteration
        const double cBD=A.cBDcam>0 && A.msFullPass>0?std::max(A.cBD,A.cBDcam+fullExtra/(pixelsBD>0?pixelsBD:std::min(256.0,double(offlineW)*offlineH))):A.cBD;
        // light paths: minimise (R_rest + A / N)(C_rest + cUnit N) over N (units of 65536: 0.5 .. 16)
        if (chooseN && nPT>0) {
            double Rrest=0, Aall=0, Crest=A.cOverhead;
            for (int t=0;t<T;++t) {
                if (mode[size_t(t)]==0) { const Model& m=md[size_t(t)]; Rrest+=m.VZ+m.Ve/kk[size_t(t)]; Aall+=m.Aph; Crest+=ptCost(t,kk[size_t(t)]); }
                else { Rrest+=md[size_t(t)].RBD; Crest+=md[size_t(t)].P*cBD; }
            }
            auto score=[&](double n) { return (Rrest+Aall/n)*(Crest+cUnit*n); };
            // never fewer than one light path per merging pixel (the rule before v4): measured on real scenes the photon
            // part was 2-5% of the path tracer's iteration variance (its sun-glint tails dominate), so the cheap count
            // only went down; more paths pay off where caustic photons carry the image (pools, glass)
            const double nMin=pathFloor/65536.0;
            Nsel=std::max(Nsel,nMin);
            static const bool debugN=std::getenv("SPECTRALGI_ADAPT_DEBUG")!=nullptr;
            if (debugN && round==0) std::fprintf(stderr,"[SpectralGI] adaptive N model: Rrest %.4g, A %.4g (A/N %.4g at N %.3g), C rest %.4g ms, light %.4g ms per unit, invN %.4g\n",
                                                  Rrest,Aall,Aall/Nsel,Nsel,Crest,cUnit,invN);
            double best=Nsel, bestScore=score(Nsel);
            for (int j=-2;j<=8;++j) {
                const double n=std::ldexp(1.0,j)*.5;              // 0.125 .. 128 x 0.5 -> clamped below
                if (n<nMin || n>16.0) continue;
                const double sc=score(n);
                if (sc<bestScore*.97) { best=n; bestScore=sc; }       // 3% hysteresis against the count in force
            }
            Nsel=best;
        }
        double R=0, C=A.cOverhead+(chooseN?cUnit*Nsel:0.0);
        for (int t=0;t<T;++t) {
            if (mode[size_t(t)]==0) { R+=ptVar(t,kk[size_t(t)]); C+=ptCost(t,kk[size_t(t)]); }
            else { R+=md[size_t(t)].RBD; C+=md[size_t(t)].P*cBD; }
        }
        if (!(R>0) || !(C>0)) break;
        toBD=toPT=0;
        for (int t=0;t<T;++t) {
            const Model& m=md[size_t(t)];
            static const double kMax=std::clamp(hostOption::real("SPECTRALGI_ADAPT_KMAX",ADAPT_MAX_K),1.0,double(ADAPT_MAX_K));
            const double k=std::clamp(std::sqrt(std::max(0.0,m.Ve)*C/(R*m.P*A.cPT)),1.0,kMax);
            if (!m.valid) { if (mode[size_t(t)]==0) kk[size_t(t)]=k; continue; }
            const double sPT=m.ptOk?ptVar(t,k)/R+ptCost(t,k)/C:1e30, sBD=m.bdOk?m.RBD/R+m.P*cBD/C:1e30;
            // hysteresis against the decision in force: to path tracing at 1.25x, back to bidirectional at 1.1x
            unsigned char next=A.mode[size_t(t)];
            if (next==1 && sPT*1.25<sBD) next=0; else if (next==0 && sBD*1.1<sPT) next=1;
            if (!m.ptOk) next=1; else if (!m.bdOk) next=0;
            mode[size_t(t)]=next;
            if (next==0) kk[size_t(t)]=k;
            if (next!=A.mode[size_t(t)]) (next?++toBD:++toPT);
        }
    }
    // ---- Global check (v0.1). The rounds above are a fixed-point iteration on the multiplier mu = R / C: a minimiser of
    // R C minimises R + mu C for mu = R* / C* (AM-GM), and R + mu C splits into independent per-tile choices - but the
    // iteration only reaches the fixed point next to the configuration in force, and with discrete modes there can be
    // several. Here mu is scanned over 2^-9 .. 2^9 times the multiplier found, for each light-path count and each cost
    // regime of the bidirectional tiles (none; their full rate; the camera rate plus the light pass's set-up cost), each
    // candidate polished once with its own R / C, with the same per-tile hysteresis; every candidate is scored with
    // the exact model, and the best one replaces the fixed point if it is 10% better (the statistics are noisy: at 3% it
    // replaced the fixed point at nearly every decision of a lake view). (PRISM, papers/adaptive: the scan
    // is within 0.2% of brute force over all assignments; a plain fixed point was 18% off on average.)
    {
        // Opt-in (SPECTRALGI_ADAPT_SCAN=1): on the two game scenes tried (coast, lake; 60 s) it rarely differed from the
        // fixed point and the image error stayed within run-to-run noise (relMSE .0271 / .0243 and .0056 / .0064 without /
        // with) - the measured variances are too noisy for its extra freedom to pay yet.
        static const bool scanOn=hostOption::integer("SPECTRALGI_ADAPT_SCAN",0)!=0;
        static const double kTop=std::clamp(hostOption::real("SPECTRALGI_ADAPT_KMAX",ADAPT_MAX_K),1.0,double(ADAPT_MAX_K));
        const bool setup=A.cBDcam>0 && A.msFullPass>0;
        auto total=[&](const std::vector<unsigned char>& mo,const std::vector<double>& ks,double N,double& R,double& C) {
            R=0; C=A.cOverhead+(chooseN?cUnit*N:0.0);
            double pixBD=0;
            for (int t=0;t<T;++t) {
                const Model& m=md[size_t(t)];
                if (mo[size_t(t)]==0) { R+=m.VZ+m.Aph/N+m.Ve/ks[size_t(t)]; C+=m.P*(ks[size_t(t)]*A.cPT+lightFallback); }
                else { R+=m.RBD; pixBD+=m.P; }
            }
            if (pixBD>0) C+=setup?std::max(pixBD*A.cBD,pixBD*A.cBDcam+fullExtra):pixBD*A.cBD;
            return R*C;
        };
        double RA=0, CA=0;
        const double FA=total(mode,kk,Nsel,RA,CA);
        if (scanOn && FA>0 && std::isfinite(FA) && RA>0 && CA>0) {
            std::vector<double> Ns;
            const double nFloor=pathFloor/65536.0;
            if (chooseN) for (int j=-2;j<=8;++j) { const double n=std::ldexp(1.0,j)*.5; if (n>=nFloor && n<=16.0) Ns.push_back(n); }
            if (Ns.empty()) Ns.push_back(Nsel);
            std::vector<unsigned char> mo(static_cast<size_t>(T)), bestMode;
            std::vector<double> ks(static_cast<size_t>(T)), bestK;
            double bestF=FA, bestN=Nsel;
            for (int regime=0;regime<3;++regime) {
                if (regime==2 && !setup) continue;
                const double cb=regime==2?A.cBDcam:A.cBD;
                for (int step=-12;step<=12;++step) for (double N : Ns) {
                    double mu=RA/CA*std::exp2(.75*step);
                    for (int polish=0;polish<2;++polish) {
                        for (int t=0;t<T;++t) {
                            const Model& m=md[size_t(t)];
                            const double k=std::clamp(std::sqrt(std::max(0.0,m.Ve)/(mu*m.P*A.cPT)),1.0,kTop);
                            const bool was=A.mode[size_t(t)]==0;
                            bool pt=was;
                            if (m.valid) {
                                const double sPT=m.VZ+m.Aph/N+m.Ve/k+mu*(m.P*(k*A.cPT+lightFallback)), sBD=m.RBD+mu*m.P*cb;
                                if (!m.ptOk) pt=false; else if (!m.bdOk || regime==0) pt=true;
                                else pt=was?!(sBD*1.1<sPT):sPT*1.25<sBD;
                            }
                            mo[size_t(t)]=pt?0:1; ks[size_t(t)]=k;
                        }
                        double R=0, C=0;
                        const double F=total(mo,ks,N,R,C);
                        if (F<bestF) { bestF=F; bestMode=mo; bestK=ks; bestN=N; }
                        if (!(R>0) || !(C>0)) break;
                        mu=R/C;
                    }
                }
            }
            if (!bestMode.empty() && bestF<.90*FA) {
                mode=bestMode; kk=bestK; if (chooseN) Nsel=bestN;
                toBD=toPT=0;
                for (int t=0;t<T;++t) if (mode[size_t(t)]!=A.mode[size_t(t)]) (mode[size_t(t)]?++toBD:++toPT);
                std::fprintf(stderr,"[SpectralGI] adaptive: global scan replaced the fixed point (model error x cost %.4g -> %.4g, %.1f%% better)\n",
                             FA,bestF,100.0*(1.0-bestF/FA));
            } else if (debugModel) std::fprintf(stderr,"[SpectralGI] adaptive: global scan confirms the fixed point (best %.4g vs %.4g)\n",bestF,FA);
        }
    }
    double kMean=0; int nk=0;
    for (int t=0;t<T;++t) {
        A.mode[size_t(t)]=mode[size_t(t)];
        if (mode[size_t(t)]) { A.k[size_t(t)]=1; continue; }
        // round to whole samples, keeping the current k while the optimum stays within half a sample of it
        int k=int(std::lround(kk[size_t(t)]));
        if (std::abs(kk[size_t(t)]-A.k[size_t(t)])<.5+1e-9 && A.k[size_t(t)]>=1) k=A.k[size_t(t)];
        A.k[size_t(t)]=(unsigned char)std::clamp(k,1,ADAPT_MAX_K);
        kMean+=A.k[size_t(t)]; ++nk;
    }
    if (debugModel && nk<T && T-nk<=8) {       // a few bidirectional tiles: why (cost model or a disqualified PT)
        double R=0; for (int t=0;t<T;++t) R+=A.mode[size_t(t)]?md[size_t(t)].RBD:ptVar(t,std::max(1,int(A.k[size_t(t)])));
        for (int t=0;t<T;++t) if (A.mode[size_t(t)]) {
            const Model& m=md[size_t(t)]; const float* v=s.data()+ADAPT_STATS*size_t(t);
            std::fprintf(stderr,"[SpectralGI] adaptive BD tile %d: valid %d ptOk %d bdOk %d, share of R: PT %.3g (VZ %.3g Ve %.3g) BD %.3g, means PT %.4g BD %.4g (se2 %.3g %.3g), PT spp %.0f\n",
                         t,m.valid,m.ptOk,m.bdOk,ptVar(t,1.0)/R,m.VZ/R,m.Ve/R,m.RBD/R,v[5],v[6],v[7],v[8],v[13]);
        }
    }
    ++A.decisions;
    const int lastPaths=A.lightPaths;
    if (chooseN) A.lightPaths=int(std::clamp(std::lround(Nsel*65536.0),32768L,1048576L));
    // stable decisions measure less often (8 -> 16 -> 32 -> 64 image iterations between measuring ones), any change
    // returns to 8: measuring iterations are pure overhead once every tile has settled
    A.period=toBD+toPT==0?std::min(64,2*A.period):8;
    int bd=0; for (unsigned char m : A.mode) bd+=m;
    char line[256];
    std::snprintf(line,sizeof(line),"decision %d: %d/%d tiles bidirectional (%+d / -%d), path-traced tiles %.2f samples/iteration, %d light paths per pass%s",
                  A.decisions,bd,T,toBD,toPT,nk?kMean/nk:0.0,A.lightPaths>0?A.lightPaths:int(pathFloor),chooseN?" (chosen)":"");
    A.log=line;
    if (toBD+toPT>0 || A.lightPaths!=lastPaths) std::fprintf(stderr,"[SpectralGI] adaptive %s\n",line);
}

} // namespace sgi
