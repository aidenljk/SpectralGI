// Display and exposure as plain CUDA kernels (no OptiX launch and stack): tone mapping of the DLSS output
// or the denoised image, centre-weighted metering, and the first-hit depth plane for the depth-tested
// composite. The OptiX raygen versions in pathtrace.cu remain as a fallback.
#include "optics.cuh"

struct DisplayArgs {
    unsigned long long dlssTex;          // display-size DLSS output (texture object), or 0
    const F4* denoised;                  // classic path (render size == output size)
    const F4* albedo;                    // w: vanilla blend coverage
    unsigned* histogram;                 // EXPOSURE_BINS (+2 diagnostics)
    const float* exposureState;
    float manual;                        // > 0: manual exposure
    unsigned* output;                    // RGBA8, bottom-up
    float* outputDepth;                  // optional depth plane after the image
    const float* compositeDepth;         // render-size first-hit view depth
    int width, height, outW, outH;
};

__device__ float exposureOf(const DisplayArgs& a) {
    if(a.manual>0.f) return a.manual;
    const float e=a.exposureState?a.exposureState[0]:0.f;
    return e>0.f?e:.83f;
}
// Continuous filmic shoulder with a neutral white point followed by sRGB (same curve as pathtrace.cu).
__device__ unsigned toDisplay(V c,float alpha,float exposure) {
    float v[3]={c.x,c.y,c.z};
    unsigned out=__float2uint_rn(sat(alpha)*255.f)<<24;
    for(int i=0;i<3;++i) {
        const float x=fmaxf(0.f,v[i])*exposure;
        const float film=sat((x*(2.51f*x+.03f))/(x*(2.43f*x+.59f)+.14f));
        const float gamma=film<=.0031308f?12.92f*film:1.055f*powf(film,1.f/2.4f)-.055f;
        out|=__float2uint_rn(sat(gamma)*255.f)<<(8*i);
    }
    return out;
}

extern "C" __global__ void display(DisplayArgs a) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=a.outW || y>=a.outH) return;
    const int at=y*a.outW+x;
    V c; float alpha;
    if(a.dlssTex) {
        const float4 v=tex2D<float4>(a.dlssTex,x+.5f,a.outH-y-.5f);    // NGX rows: top down
        c=vec(v.x,v.y,v.z); alpha=sat(v.w);
        // Exposure follows the reconstructed image (sparse 1/16 subset, centre weighted).
        if(a.histogram && !(x&3) && !(y&3)) {
            const float ev=log2f(fmaxf(luminance(c),1e-7f));
            const int bin=min(EXPOSURE_BINS-1,max(0,int((ev+16.f)*(EXPOSURE_BINS/20.f))));
            const float cx=(x+.5f)/a.outW-.5f, cy=(y+.5f)/a.outH-.5f;
            atomicAdd(a.histogram+bin,cx*cx+cy*cy<.09f?2u:1u);
        }
    } else {
        c=color3(a.denoised[at]); alpha=a.albedo[at].w;
    }
    a.output[at]=toDisplay(c,alpha,exposureOf(a));
    if(a.outputDepth && a.compositeDepth) {
        // Nearest first-hit depth around the render pixel shown here (3x3).
        const int rx=min(a.width-1,int((x+.5f)*a.width/float(a.outW))), ry=min(a.height-1,int((y+.5f)*a.height/float(a.outH)));
        float z=1e4f;
        for(int dy=-1;dy<=1;++dy) for(int dx=-1;dx<=1;++dx)
            z=fminf(z,a.compositeDepth[min(a.height-1,max(0,ry+dy))*a.width+min(a.width-1,max(0,rx+dx))]);
        a.outputDepth[at]=z;
    }
}

// Runs once per frame (one warp): robust mean of the 45..97th percentile in log2 space, partial adaptation,
// asymmetric speed, and highlight protection: the 99th percentile is kept at or below 3x the white point's
// shoulder entry, so a dark centre (backlit glass) does not blow out the sunlit surroundings.
extern "C" __global__ void exposure(unsigned* bins,float* state,float ev) {
    if(threadIdx.x) return;
    float total=0.f;
    for(int i=0;i<EXPOSURE_BINS;++i) total+=float(bins[i]);
    if(bins[EXPOSURE_BINS+1]) state[2]=float(bins[EXPOSURE_BINS])/float(bins[EXPOSURE_BINS+1]);
    bins[EXPOSURE_BINS]=bins[EXPOSURE_BINS+1]=0u;
    if(total<1.f) return;
    const float lo=.45f*total,hi=.97f*total,top=.99f*total;
    float acc=0.f,sum=0.f,weight=0.f,bright=-16.f;
    for(int i=0;i<EXPOSURE_BINS;++i) {
        const float c=float(bins[i]), a=fmaxf(acc,lo), b=fminf(acc+c,hi);
        const float level=(i+.5f)*(20.f/EXPOSURE_BINS)-16.f;
        if(b>a) { sum+=level*(b-a); weight+=b-a; }
        if(acc<top) bright=level;
        acc+=c;
        bins[i]=0u;
    }
    if(weight<=0.f) return;
    const float average=sum/weight;
    float target=clampf(log2f(.25f)-.80f*average+ev,-4.f,7.f);
    target=fminf(target,log2f(3.f)-bright+ev);          // highlight protection
    float now=state[0]>0.f?log2f(state[0]):target;
    if(!(now==now)) now=target;
    now+=(target-now)*(target>now?.035f:.07f);
    state[0]=exp2f(now);
    state[1]=exp2f(average);
}
