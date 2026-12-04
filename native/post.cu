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
    const float4* glare;                 // summed glare pyramid at half display size (display-relative), or null
    int gw, gh;
    const unsigned* glareAny;            // != 0: some pixel of this frame is above display white (else no glare at all)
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
// Glare levels are float4 (16-byte loads; w unused).
__device__ V texel4(const float4* img,int at) { const float4 v=img[at]; return vec(v.x,v.y,v.z); }
__device__ V bilinear4(const float4* img,int w,int h,float fx,float fy) {
    fx=clampf(fx,0.f,w-1.f); fy=clampf(fy,0.f,h-1.f);
    const int x0=int(fx), y0=int(fy), x1=min(x0+1,w-1), y1=min(y0+1,h-1);
    const float ax=fx-x0, ay=fy-y0;
    return mix3(mix3(texel4(img,y0*w+x0),texel4(img,y0*w+x1),ax),mix3(texel4(img,y1*w+x0),texel4(img,y1*w+x1),ax),ay);
}
// Premultiplied RGBA8: rgb = a T + (1-a) S, alpha = a + (1-a) av; the composite then gives a T + (1-a)(S + dst (1-av)).
__device__ unsigned packPremultiplied(V T,float a,V S,float av) {
    const float A=sat(a+(1.f-a)*av);
    const V rgb=T*a+S*(1.f-a);
    return __float2uint_rn(A*255.f)<<24 | __float2uint_rn(sat(rgb.z)*255.f)<<16 |
           __float2uint_rn(sat(rgb.y)*255.f)<<8 | __float2uint_rn(sat(rgb.x)*255.f);
}
__device__ V encode3(V d) { return vec(filmEncode(d.x),filmEncode(d.y),filmEncode(d.z)); }

// Sum of v over the (16 x 16) block, valid in thread 0; every thread of the block must call it.
__device__ float blockSum(float v,float* shared) {
    for(int o=16;o>0;o>>=1) v+=__shfl_xor_sync(0xffffffffu,v,o);
    const int t=threadIdx.y*blockDim.x+threadIdx.x;
    if(!(t&31)) shared[t>>5]=v;
    __syncthreads();
    float s=0.f;
    if(!t) for(int i=0;i<int(blockDim.x*blockDim.y)/32;++i) s+=shared[i];
    return s;
}
extern "C" __global__ void display(DisplayArgs a) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    const bool inside=x<a.outW && y<a.outH;
    float alpha=0.f;
    const V c=inside?sourceColor(a,x,y,alpha):gray(0.f);
    // Exposure follows the reconstructed image (sparse 1/16 subset, centre weighted); the photopic and scotopic sums
    // give the eye model the S/P ratio of the light. The sums go through a block reduction (one atomic per block: as
    // per-pixel atomics on two addresses they cost ~.25 ms at 2560x1600) and only with the eye model (their only user).
    const bool metered=inside && a.histogram && !(x&3) && !(y&3);
    if(metered) {   // lanes of a warp that fall into the same bin add their weights with one atomic
        const float Y=luminance(c);
        const float cx=(x+.5f)/a.outW-.5f, cy=(y+.5f)/a.outH-.5f;
        const int bin=exposureBin(log2f(fmaxf(Y,1e-12f)));
        const unsigned active=__activemask(), group=__match_any_sync(active,bin);
        const unsigned centre=__ballot_sync(active,cx*cx+cy*cy<.09f)&group;   // weight 2 in the centre, else 1
        if(int((threadIdx.y*blockDim.x+threadIdx.x)&31u)==__ffs(group)-1) atomicAdd(a.histogram+bin,unsigned(__popc(group)+__popc(centre)));
    }
    // (with the glare pyramid its source pass, which reads the same pixels, adds these sums)
    if(a.histogram && a.eye.on && !a.eye.glare) {   // uniform over the grid: every thread reaches the block reduction
        __shared__ float partial[32];
        const float Y=metered?luminance(c):0.f, P=Y>0.f?Y:0.f, S=Y>0.f?eyeScotopic(c):0.f;
        const float sumP=blockSum(P,partial);
        __syncthreads();
        const float sumS=blockSum(S,partial);
        if(!(threadIdx.x|threadIdx.y) && sumP>0.f) {
            atomicAdd(reinterpret_cast<float*>(a.histogram+EXPOSURE_BINS+2),sumP);
            atomicAdd(reinterpret_cast<float*>(a.histogram+EXPOSURE_BINS+3),sumS);
        }
    }
    if(!inside) return;
    const int at=y*a.outW+x;
    unsigned out;
    if(eyeActive(a)) {
        const float* s=a.exposureState;
        V d=eyeDisplayLinear(c,s)*a.eye.ev;
        V g=gray(0.f);
        if(a.eye.glare && (!a.eye.glareAny || *a.eye.glareAny))
            g=bilinear4(a.eye.glare,a.eye.gw,a.eye.gh,(x+.5f)*.5f-.5f,(y+.5f)*.5f-.5f);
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
// any: set when some pixel is above white (warp-aggregated); the later passes do nothing without it.
// It also adds the eye's photopic / scotopic metering sums of the display pass's 1/16 subset (display pixels with x, y
// multiples of 4 = the first texel of the threads with even x, y): one atomic per block.
extern "C" __global__ void glareSource(DisplayArgs a,float4* dst,int dw,int dh,unsigned* any) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    const bool inside=x<dw && y<dh;
    const float* s=a.exposureState;
    V sum=gray(0.f);
    float P=0.f, S=0.f;
    if(inside) {
        for(int k=0;k<4;++k) {
            const int sx=min(a.outW-1,2*x+(k&1)), sy=min(a.outH-1,2*y+(k>>1));
            float alpha;
            const V c=sourceColor(a,sx,sy,alpha);
            if(!k && !(x&1) && !(y&1)) { const float Y=luminance(c); if(Y>0.f) { P=Y; S=eyeScotopic(c); } }
            const V d=eyeDisplayLinear(c,s)*a.eye.ev;
            const float l=luminance(d);
            if(l>1.f) sum=sum+d*(1.f-1.f/l);
        }
        dst[y*dw+x]=make_float4(sum.x*.25f,sum.y*.25f,sum.z*.25f,0.f);
    }
    const unsigned above=__ballot_sync(0xffffffffu,maximum(sum)>0.f);
    if(any && above && (threadIdx.x+threadIdx.y*blockDim.x)%32==unsigned(__ffs(above)-1)) atomicOr(any,1u);
    if(a.histogram) {
        __shared__ float partial[32];
        const float sumP=blockSum(P,partial);
        __syncthreads();
        const float sumS=blockSum(S,partial);
        if(!(threadIdx.x|threadIdx.y) && sumP>0.f) {
            atomicAdd(reinterpret_cast<float*>(a.histogram+EXPOSURE_BINS+2),sumP);
            atomicAdd(reinterpret_cast<float*>(a.histogram+EXPOSURE_BINS+3),sumS);
        }
    }
}
// Next level: average of 4 bilinear taps of the finer level at (2x+.5 +- 1, 2y+.5 +- 1), i.e. the 4x4 box over finer
// texels 2x-1 .. 2x+2 (indices clamped like the taps' coordinates: identical results, 16 aligned loads).
extern "C" __global__ void glareDown(const float4* src,int sw,int sh,float4* dst,int dw,int dh,const unsigned* any) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=dw || y>=dh || (any && !*any)) return;
    float4 sum=make_float4(0.f,0.f,0.f,0.f);
    for(int j=-1;j<=2;++j) {
        const int row=min(sh-1,max(0,2*y+j))*sw;
        for(int i=-1;i<=2;++i) {
            const float4 v=src[row+min(sw-1,max(0,2*x+i))];
            sum.x+=v.x; sum.y+=v.y; sum.z+=v.z;
        }
    }
    dst[y*dw+x]=make_float4(sum.x*(1.f/16.f),sum.y*(1.f/16.f),sum.z*(1.f/16.f),0.f);
}
// Summation from coarse to fine: dst = eta level + 3x3-tent upsample of the coarser sum (null at the coarsest level).
// The tent (weights 1 2 1 per axis on bilinear taps at fx + {-.5, 0, .5}, fx = (x+.5)/2 - .5) touches 3 coarse texels
// per axis: weights (5, 10, 1)/16 on c-1, c, c+1 for even x = 2c, (1, 10, 5)/16 for odd x (clamped indices: identical
// to the clamped taps), 9 loads instead of 36.
extern "C" __global__ void glareUp(const float4* level,const float4* coarse,int cw,int ch,float eta,float4* dst,int dw,int dh,
                                   const unsigned* any) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=dw || y>=dh || (any && !*any)) return;
    const float4 l=level[y*dw+x];
    float vx=l.x*eta, vy=l.y*eta, vz=l.z*eta;
    if(coarse) {
        const int cx=x>>1, cy=y>>1;
        const float wx[3]={x&1?1.f:5.f,10.f,x&1?5.f:1.f}, wy[3]={y&1?1.f:5.f,10.f,y&1?5.f:1.f};
        float ux=0.f, uy=0.f, uz=0.f;
        for(int j=0;j<3;++j) {
            const int row=min(ch-1,max(0,cy+j-1))*cw;
            float rx=0.f, ry=0.f, rz=0.f;
            for(int i=0;i<3;++i) {
                const float4 v=coarse[row+min(cw-1,max(0,cx+i-1))];
                rx+=wx[i]*v.x; ry+=wx[i]*v.y; rz+=wx[i]*v.z;
            }
            ux+=wy[j]*rx; uy+=wy[j]*ry; uz+=wy[j]*rz;
        }
        vx+=ux*(1.f/256.f); vy+=uy*(1.f/256.f); vz+=uz*(1.f/256.f);
    }
    dst[y*dw+x]=make_float4(vx,vy,vz,0.f);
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
