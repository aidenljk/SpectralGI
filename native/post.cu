// Display and exposure as plain CUDA kernels (no OptiX launch and stack): tone mapping of the DLSS output
// or the denoised image, centre-weighted metering, the human eye model (adaptation, rod vision, glare) and the
// first-hit depth plane for the depth-tested composite. The OptiX raygen versions in pathtrace.cu remain as a fallback.
#include "optics.cuh"

__device__ V finitePost(V v) {
    auto f=[](float x) { return (__float_as_uint(x)&0x7f800000u)!=0x7f800000u?x:0.f; };
    return vec(f(v.x),f(v.y),f(v.z));
}

// Eye model inputs of the display pass.
struct EyeArgs {
    int on;                              // eye model (camera[C_AMBIENT] < 0)
    float ev;                            // exposure compensation as a factor
    const V* glare;                      // summed glare pyramid at half display size (display-relative), or null
    int gw, gh;
    float fwd[3], right[3], up[3], tanY, aspect;   // camera (key-light veil)
    float sunY;                          // sun elevation (sine): vanilla sky modulation by day only
};
struct DisplayArgs {
    unsigned long long dlssTex;          // display-size DLSS output (texture object), or 0
    const F4* denoised;                  // classic path (render size == output size)
    const F4* albedo;                    // w: vanilla blend coverage
    unsigned* histogram;                 // EXPOSURE_SLOTS
    const float* exposureState;          // EYE_STATE_FLOATS
    float manual;                        // > 0: manual exposure
    unsigned* output;                    // RGBA8, bottom-up, premultiplied alpha (composite: ONE, ONE_MINUS_SRC_ALPHA)
    float* outputDepth;                  // optional depth plane after the image
    const float* compositeDepth;         // render-size first-hit view depth
    int width, height, outW, outH;
    EyeArgs eye;
    float dlssScale;                     // the DLSS output is pre-exposed (radiance x this)
};

__device__ float exposureOf(const DisplayArgs& a) {
    if(a.manual>0.f) return a.manual;
    const float e=a.exposureState?a.exposureState[0]:0.f;
    return e>0.f?e:.83f;
}
__device__ bool eyeActive(const DisplayArgs& a) {
    return a.eye.on && a.manual<=0.f && a.exposureState && a.exposureState[11]>.5f;
}
__device__ V sourceColor(const DisplayArgs& a,int x,int y,float& alpha) {
    if(a.dlssTex) {
        const float4 v=tex2D<float4>(a.dlssTex,x+.5f,a.outH-y-.5f);    // NGX rows: top down
        alpha=sat(v.w);
        return finitePost(vec(v.x,v.y,v.z)*(a.dlssScale>0.f?1.f/a.dlssScale:1.f));
    }
    const int at=y*a.outW+x;
    alpha=a.albedo[at].w;
    return finitePost(color3(a.denoised[at]));
}
__device__ V bilinear3(const V* img,int w,int h,float fx,float fy) {
    fx=clampf(fx,0.f,w-1.f); fy=clampf(fy,0.f,h-1.f);
    const int x0=int(fx), y0=int(fy), x1=min(x0+1,w-1), y1=min(y0+1,h-1);
    const float ax=fx-x0, ay=fy-y0;
    return mix3(mix3(img[y0*w+x0],img[y0*w+x1],ax),mix3(img[y1*w+x0],img[y1*w+x1],ax),ay);
}
// Premultiplied RGBA8: rgb = a T + (1-a) S, alpha = a + (1-a) av; the composite then gives a T + (1-a)(S + dst (1-av)).
__device__ unsigned packPremultiplied(V T,float a,V S,float av) {
    const float A=sat(a+(1.f-a)*av);
    const V rgb=T*a+S*(1.f-a);
    return __float2uint_rn(A*255.f)<<24 | __float2uint_rn(sat(rgb.z)*255.f)<<16 |
           __float2uint_rn(sat(rgb.y)*255.f)<<8 | __float2uint_rn(sat(rgb.x)*255.f);
}
__device__ V encode3(V d) { return vec(filmEncode(d.x),filmEncode(d.y),filmEncode(d.z)); }

extern "C" __global__ void display(DisplayArgs a) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=a.outW || y>=a.outH) return;
    const int at=y*a.outW+x;
    float alpha;
    const V c=sourceColor(a,x,y,alpha);
    // Exposure follows the reconstructed image (sparse 1/16 subset, centre weighted); the photopic and scotopic sums
    // give the eye model the S/P ratio of the light.
    if(a.histogram && !(x&3) && !(y&3)) {
        const float Y=luminance(c);
        const float cx=(x+.5f)/a.outW-.5f, cy=(y+.5f)/a.outH-.5f;
        atomicAdd(a.histogram+exposureBin(log2f(fmaxf(Y,1e-12f))),cx*cx+cy*cy<.09f?2u:1u);
        if(Y>0.f) {
            atomicAdd(reinterpret_cast<float*>(a.histogram+EXPOSURE_BINS+2),Y);
            atomicAdd(reinterpret_cast<float*>(a.histogram+EXPOSURE_BINS+3),eyeScotopic(c));
        }
    }
    unsigned out;
    if(eyeActive(a)) {
        const float* s=a.exposureState;
        V d=eyeDisplayLinear(c,s)*a.eye.ev;
        V g=gray(0.f);
        if(a.eye.glare) g=bilinear3(a.eye.glare,a.eye.gw,a.eye.gh,(x+.5f)*.5f-.5f,(y+.5f)*.5f-.5f);
        // Veil of the sun / moon (not in the image: the real-time sky is vanilla's and the traced disc is clamped):
        // L_veil = E psf(theta) x the visible share of the disc.
        const V E=vec(s[12],s[13],s[14]);
        if(maximum(E)>0.f) {
            float vis=0.f;
            for(int i=0;i<EYE_KEY_RAYS;++i) vis+=s[20+i];
            vis*=1.f/EYE_KEY_RAYS;
            if(vis>0.f) {
                const float px=(2.f*(x+.5f)/a.outW-1.f)*a.eye.tanY*a.eye.aspect, py=(2.f*(y+.5f)/a.outH-1.f)*a.eye.tanY;
                const V dir=unit(vec(a.eye.fwd[0],a.eye.fwd[1],a.eye.fwd[2])+vec(a.eye.right[0],a.eye.right[1],a.eye.right[2])*px+
                                 vec(a.eye.up[0],a.eye.up[1],a.eye.up[2])*py);
                const V k=vec(s[16],s[17],s[18]);
                const V h=dir-k;
                const float theta=2.f*asinf(fminf(1.f,.5f*sqrtf(dot3(h,h))))*(180.f/PI);   // chord: exact near 0
                g=g+eyeDisplayLinear(E*(vis*eyeGlarePsf(theta)),s)*a.eye.ev;
            }
        }
        const V T=encode3(d+g);
        // Vanilla's sky (alpha < 1 pixels) at the eye's brightness by day: dimmed with premultiplied alpha, brightened
        // towards white (looking out of a dark cave the sky blows out); the glare veils it like the traced image.
        V S=gray(0.f); float av=0.f;
        if(alpha<1.f) {
            const float wd=sat((a.eye.sunY+.05f)*8.f);
            float q=1.f;
            const float Y=luminance(c);
            if(Y>0.f && wd>0.f) {
                const float nominal=filmEncode(.45f*Y);   // vanilla's day sky ~ our sky at a fixed exposure of .45
                q=filmEncode(luminance(eyeDisplayLinear(c,s))*a.eye.ev)/fmaxf(nominal,1e-3f);
                q=1.f+(q-1.f)*wd;
            }
            const float bright=q>1.f?sat(.6f*(q-1.f)/.4f):0.f, keep=fminf(q,1.f);
            const V G=encode3(g);
            const V W=gray(1.f)-(gray(1.f)-gray(bright))*(gray(1.f)-G);
            S=W; av=1.f-keep*(1.f-maximum(W));
        }
        out=packPremultiplied(T,alpha,S,av);
    } else {
        const float e=exposureOf(a);
        out=packPremultiplied(encode3(c*e),alpha,gray(0.f),0.f);
    }
    a.output[at]=out;
    if(a.outputDepth && a.compositeDepth) {
        // Nearest first-hit depth around the render pixel shown here (3x3).
        const int rx=min(a.width-1,int((x+.5f)*a.width/float(a.outW))), ry=min(a.height-1,int((y+.5f)*a.height/float(a.outH)));
        float z=1e4f;
        for(int dy=-1;dy<=1;++dy) for(int dx=-1;dx<=1;++dx)
            z=fminf(z,a.compositeDepth[min(a.height-1,max(0,ry+dy))*a.width+min(a.width-1,max(0,rx+dx))]);
        a.outputDepth[at]=z;
    }
}

// ---------------------------------------------------------------- Glare pyramid (eye model)
// Level 0 (half display size): the part of each pixel above display white (display-relative, after the eye mapping),
// i.e. the light the display cannot show and whose scattering in the eye it therefore cannot cause either (2x2 box).
extern "C" __global__ void glareSource(DisplayArgs a,V* dst,int dw,int dh) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=dw || y>=dh) return;
    const float* s=a.exposureState;
    V sum=gray(0.f);
    for(int k=0;k<4;++k) {
        const int sx=min(a.outW-1,2*x+(k&1)), sy=min(a.outH-1,2*y+(k>>1));
        float alpha;
        const V d=eyeDisplayLinear(sourceColor(a,sx,sy,alpha),s)*a.eye.ev;
        const float l=luminance(d);
        if(l>1.f) sum=sum+d*(1.f-1.f/l);
    }
    dst[y*dw+x]=sum*.25f;
}
// Next level: average of 4 bilinear taps (4x4 tent) of the finer level.
extern "C" __global__ void glareDown(const V* src,int sw,int sh,V* dst,int dw,int dh) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=dw || y>=dh) return;
    const float cx=2.f*x+.5f, cy=2.f*y+.5f;
    V sum=bilinear3(src,sw,sh,cx-1.f,cy-1.f)+bilinear3(src,sw,sh,cx+1.f,cy-1.f)+
          bilinear3(src,sw,sh,cx-1.f,cy+1.f)+bilinear3(src,sw,sh,cx+1.f,cy+1.f);
    dst[y*dw+x]=sum*.25f;
}
// Summation from coarse to fine: dst = eta level + 3x3-tent upsample of the coarser sum (null at the coarsest level).
extern "C" __global__ void glareUp(const V* level,const V* coarse,int cw,int ch,float eta,V* dst,int dw,int dh) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=dw || y>=dh) return;
    V v=level[y*dw+x]*eta;
    if(coarse) {
        const float fx=(x+.5f)*.5f-.5f, fy=(y+.5f)*.5f-.5f;
        V u=gray(0.f);
        for(int j=-1;j<=1;++j) for(int i=-1;i<=1;++i)
            u=u+bilinear3(coarse,cw,ch,fx+i*.5f,fy+j*.5f)*((i?1.f:2.f)*(j?1.f:2.f));
        v=v+u*(1.f/16.f);
    }
    dst[y*dw+x]=v;
}

// Runs once per frame (one warp): robust mean of the 45..97th percentile in log2 space. Without the eye model: partial
// adaptation, asymmetric speed, and highlight protection (the 99th percentile is kept at or below 3x the white point's
// shoulder entry, so a dark centre (backlit glass) does not blow out the sunlit surroundings). With it: one step of
// the eye's adaptation (optics.cuh eyeUpdate) over dt seconds; no highlight protection (bright light is allowed to be
// too bright for the display: that is how it looks).
extern "C" __global__ void exposure(unsigned* bins,float* state,float ev,float dt,int eye) {
    if(threadIdx.x) return;
    if(bins[EXPOSURE_BINS+1]) state[2]=float(bins[EXPOSURE_BINS])/float(bins[EXPOSURE_BINS+1]);
    const float sumY=reinterpret_cast<float*>(bins)[EXPOSURE_BINS+2], sumS=reinterpret_cast<float*>(bins)[EXPOSURE_BINS+3];
    bins[EXPOSURE_BINS]=bins[EXPOSURE_BINS+1]=bins[EXPOSURE_BINS+2]=bins[EXPOSURE_BINS+3]=0u;
    float average,bright;
    const bool ok=exposureMean(bins,average,bright);
    for(int i=0;i<EXPOSURE_BINS;++i) bins[i]=0u;
    if(!ok) return;
    if(eye) {
        eyeUpdate(state,average,sumY>0.f?sumS/sumY:2.5f,dt);
        state[0]*=exp2f(ev);
        state[1]=exp2f(average);
        return;
    }
    state[11]=0.f;
    float target=clampf(log2f(.25f)-.70f*average+ev,-4.f,7.f);
    target=fminf(target,log2f(3.f)-bright+ev);          // highlight protection
    float now=state[0]>0.f?log2f(state[0]):target;
    if(!(now==now) || now>9.f) now=target;             // also after the eye model (scales of ~1e5 at night)
    now+=(target-now)*(target>now?.035f:.07f);
    state[0]=exp2f(now);
    state[1]=exp2f(average);
}
