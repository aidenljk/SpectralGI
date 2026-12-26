#pragma once
// Conditional resampling of a finite set of independent or stratified
// candidates. Each candidate must have the reference proposal as its
// marginal distribution. With probability floor a uniform draw protects
// support, even with a black score or a user-defined material.
namespace resampling {
struct Selection {
    float sum,chosen;
    int fallback;
    bool uniform;
};
SG Selection begin(int count,float floor,unsigned& seed) {
    const int index=min(count-1,int(random01(seed)*count));
    return {0.f,0.f,index,random01(seed)<floor};
}
SG bool accept(Selection& r,float score,int i,float u) {
    if(!(score>=0.f && score<1.e30f)) score=0.f;
    const bool first=r.sum==0.f;
    r.sum+=score;
    const bool take=(r.uniform || !(r.sum>0.f))?i==r.fallback:
                    first || score>r.sum*u;
    if(take) r.chosen=score;
    return take;
}
SG float correction(const Selection& r,int count,float floor) {
    // Conditional on the set, E[f_J / (count * Pr(J))] is the ordinary
    // sample mean. MIS still uses its original reference probabilities.
    return r.sum>0.f?1.f/(floor+(1.f-floor)*count*(r.chosen/r.sum)):1.f;
}
SG float stratum(unsigned shift,int i,int count) {
    // An exact cyclic rotation of the 24-bit grid.
    return ((shift+unsigned(i)*(16777216u/unsigned(count)))&16777215u)*(1.f/16777216.f);
}
} // namespace resampling
