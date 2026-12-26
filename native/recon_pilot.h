#pragma once
#include <algorithm>
#include <array>
#include <cmath>

// Spend the existing, non-film path-tracing pilots on both camera
// estimators. Compare equal numbers of full-image, two-sample trials.
// Keep the two initial reconnected trials identical to normal coverage
// measurement. For sparse water, complete a balanced crossover. The two
// groups have equal mean time index so linear drift cancels.
// Never use the decision to weight an image sample or to terminate it.
struct ReconPilot {
    static constexpr int first=4, rounds=16, pairs=rounds/2;
    std::array<double,pairs> time[2]{};
    int count[2]{};
    double cost[2]{}, loss[2]{};
    int choice=-1;

    static constexpr bool active(int local,double share) {
        if(local<first || local>=first+rounds) return false;
        // In water-dominated shots even temporary plain trials change
        // within-tile moment estimates enough to destabilize allocation.
        // Never mix pilots there. Missing coverage is not a low share.
        return local<first+2 || (share>=.005 && share<.25);
    }
    static constexpr bool preview(int local,double share) {
        // Wait for the unchanged four-sample support census.
        return local==first+2 && active(local,share);
    }
    static constexpr bool connect(int local) {
        constexpr char order[]="AABBBBAAABBABAAB";
        return local>=first && local<first+rounds && order[local-first]=='A';
    }

    void record(bool recon,double msPerSample) {
        const int i=recon?1:0;
        if(count[i]<pairs && msPerSample>0 && std::isfinite(msPerSample))
            time[i][count[i]++]=msPerSample;
    }

    // Compare one matched pair of two-sample estimates. Tile residuals
    // account for local correlation. The two-standard-error margin is a
    // conservative veto, not a confidence interval for a heavy-tailed image.
    // Only subsequent pilot and image iterations may change technique.
    template<class Read>
    int paired(int tiles,double plainMs,double reconMs,Read read) {
        if(choice>=0 || tiles<2 || !(plainMs>0. && reconMs>0.) ||
           !std::isfinite(plainMs) || !std::isfinite(reconMs)) return choice;
        double sum[2]{};
        for(int t=0;t<tiles;++t) for(int i=0;i<2;++i) {
            const double x=read(t,i);
            if(!(x>=0. && std::isfinite(x))) return choice;
            sum[i]+=x;
        }
        if(!(sum[0]>0. && sum[1]>0.)) return choice;
        const double ratio=sum[1]/sum[0];
        double residual=0.;
        for(int t=0;t<tiles;++t) {
            const double d=read(t,1)-ratio*read(t,0);
            residual+=d*d;
        }
        if(!std::isfinite(residual)) return choice;
        const double se=std::sqrt(residual*tiles/(tiles-1.))/sum[0];
        const double low=ratio-2.*se;
        cost[0]=plainMs; cost[1]=reconMs;
        loss[0]=sum[0]; loss[1]=sum[1];
        choice=1.15*low>=1. && .92*low*reconMs>plainMs ? 0 : 1;
        return choice;
    }

    // A missing timing or invalid statistic leaves the coverage decision
    // in charge. Only disable the existing technique for a clear saving
    // and a small predicted variance penalty. The pooled pilot statistic
    // is robust, so do not trade a large color improvement for speed.
    int decide(double plain,double recon) {
        if(choice>=0 || count[0]!=pairs || count[1]!=pairs ||
           !(plain>0 && recon>0 && std::isfinite(plain) && std::isfinite(recon))) return choice;
        for(int i=0;i<2;i++) {
            auto& t=time[i];
            std::sort(t.begin(),t.end());
            cost[i]=.5*(t[pairs/2-1]+t[pairs/2]);
        }
        loss[0]=plain; loss[1]=recon;
        const double work[2]={cost[0]*plain,cost[1]*recon};
        choice=work[0]<.92*work[1] && plain<=1.15*recon ? 0 : 1;
        return choice;
    }
};
