// Display and exposure as plain CUDA kernels (no OptiX launch and stack): tone mapping of the DLSS output
// or the denoised image, centre-weighted metering, the light look (bloom of strong light, night look of weak light;
// optics.cuh) and the first-hit depth plane for the depth-tested composite. The OptiX raygen versions in pathtrace.cu
// remain as a fallback (no bloom there).
#include "optics.cuh"

__device__ V finitePost(V v) {
    auto f=[](float x) { return (__float_as_uint(x)&0x7f800000u)!=0x7f800000u?x:0.f; };
    return vec(f(v.x),f(v.y),f(v.z));
}

// Light look inputs of the display pass.
struct LookArgs {
    float bloom, night;                  // strengths (0 = off)
    const float4* bloomSum;              // summed bloom pyramid at half display size (display-relative), or null
    int gw, gh;
    const unsigned* bloomAny;            // != 0: some pixel of this frame is above the bloom threshold
};
struct DisplayArgs {
    unsigned long long dlssTex;          // display-size DLSS output (texture object), or 0
    const F4* denoised;                  // classic path (render size == output size)
    const F4* albedo;                    // w: vanilla blend coverage
    unsigned* histogram;                 // EXPOSURE_SLOTS
    const float* exposureState;          // EXPOSURE_STATE_FLOATS
    float manual;                        // > 0: manual exposure
    unsigned* output;                    // RGBA8, bottom-up, premultiplied alpha (composite: ONE, ONE_MINUS_SRC_ALPHA)
    float* outputDepth;                  // optional depth plane after the image
    const float* compositeDepth;         // render-size first-hit view depth
    int width, height, outW, outH;
    LookArgs look;
    float dlssScale;                     // the DLSS output is pre-exposed (radiance x this)
    unsigned long long diffuseTex, specularTex;   // render-size DLSS albedo guides (NGX rows: top down), or 0
    int reflected;                       // 1: meter reflected luminance (SPECTRALGI_METER=reflected, tests)
    int staticFrames;
    const PixelInfo* pixels;
    ushort4* still;                       // stationary display history, premultiplied RGBA16
    TurnResolve turn;
    TerrainFog fog;
};
// Illumination metering (an incident-light meter): the histogram gets the luminance a grey card (METER_GREY) would have
// under each pixel's light, i.e. the pixel's luminance over its albedo. Metering reflected luminance let dark textures
// set the exposure: a view centred on dark green leaves at noon was exposed 3x brighter than the open view next to it,
// which blew the sunlit ground out to white while the leaves stayed dark. Pixels without a usable albedo (sky, black)
// are not metered.
constexpr float METER_GREY=.18f, METER_ALBEDO_MIN=.03f;
__device__ float meterAlbedo(const DisplayArgs& a,int x,int y) {
    if(a.reflected) return METER_GREY;
    const int rx=min(a.width-1,int((x+.5f)*a.width/float(a.outW))), ry=min(a.height-1,int((y+.5f)*a.height/float(a.outH)));
    if(a.diffuseTex) {
        // Fog is a display colour divided by exposure, not illumination on the object.
        if(a.pixels[ry*a.width+rx].fog>.05f) return 0.f;
        const float4 d=tex2D<float4>(a.diffuseTex,rx+.5f,a.height-ry-.5f);
        const float4 s=a.specularTex?tex2D<float4>(a.specularTex,rx+.5f,a.height-ry-.5f):make_float4(0.f,0.f,0.f,0.f);
        return luminance(vec(d.x+s.x,d.y+s.y,d.z+s.z));
    }
    if(a.albedo && a.outW==a.width && a.outH==a.height) return luminance(color3(a.albedo[y*a.outW+x]));
    return METER_GREY;   // no guide: reflected-light metering
}

__device__ float exposureOf(const DisplayArgs& a) {
    if(a.manual>0.f) return a.manual;
    const float e=a.exposureState?a.exposureState[0]:0.f;
    return e>0.f?e:.83f;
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
// Pyramid levels are float4 (16-byte loads; w unused).
__device__ V texel4(const float4* img,int at) { const float4 v=img[at]; return vec(v.x,v.y,v.z); }
__device__ V bilinear4(const float4* img,int w,int h,float fx,float fy) {
    fx=clampf(fx,0.f,w-1.f); fy=clampf(fy,0.f,h-1.f);
    const int x0=int(fx), y0=int(fy), x1=min(x0+1,w-1), y1=min(y0+1,h-1);
    const float ax=fx-x0, ay=fy-y0;
    return mix3(mix3(texel4(img,y0*w+x0),texel4(img,y0*w+x1),ax),mix3(texel4(img,y1*w+x0),texel4(img,y1*w+x1),ax),ay);
}
__device__ unsigned rgba8(V rgb,float a) {
    return __float2uint_rn(sat(a)*255.f)<<24 | __float2uint_rn(sat(rgb.z)*255.f)<<16 |
           __float2uint_rn(sat(rgb.y)*255.f)<<8 | __float2uint_rn(sat(rgb.x)*255.f);
}
// For a slow turn, take one more sample along the ray, never the output of a
// previous blend. A rotation has no parallax, so even the sky uses this flow.
__device__ void turnSample(const DisplayArgs& a,int x,int y,int rx,int ry,V& rgb,float& alpha) {
    float u,v;
    if(a.turn.classic) {
        const F4 p=a.turn.classic[ry*a.width+rx];
        if(p.w<=0.f) return;
        u=p.x-.5f; v=p.y-.5f;
    } else {
        const float2 d=tex2D<float2>(a.turn.motion,rx+.5f,a.height-ry-.5f);
        u=x+d.x*a.outW/a.width; v=y-d.y*a.outH/a.height;
    }
    if(!(u>=0.f && v>=0.f && u<a.outW-1 && v<a.outH-1)) return;
    const int ix=int(u), iy=int(v);
    const float fx=u-ix, fy=v-iy;
    V old=gray(0.f);
    float oldA=0.f;
    for(int j=0;j<2;++j) for(int i=0;i<2;++i) {
        const unsigned c=a.turn.previous[(iy+j)*a.outW+ix+i];
        const float w=(i?fx:1.f-fx)*(j?fy:1.f-fy)*(1.f/255.f);
        old=old+vec(float(c&255u),float((c>>8)&255u),float((c>>16)&255u))*w;
        oldA+=float(c>>24)*w;
    }
    const V delta=old-rgb;
    const float change=fmaxf(fabsf(oldA-alpha),fmaxf(maximum(delta),maximum(-delta)));
    // Classic samples are one render pixel apart, not one reconstructed display pixel.
    const float w=.46f*(1.f-smooth01(a.turn.classic?(change-.18f)*3.f:(change-.06f)*6.f));
    rgb=rgb+delta*w;
    alpha+=(oldA-alpha)*w;
}

// Premultiplied RGBA8: rgb = a T + (1-a) S, alpha = a; the composite then gives a T + (1-a)(S + dst).
__device__ unsigned packPremultiplied(DisplayArgs a,int at,int x,int y,V T,float A,V S) {
    V rgb=T*A+S*(1.f-A);
    if(a.still || a.turn.current) {
        const int rx=min(a.width-1,int((x+.5f)*a.width/float(a.outW))), ry=min(a.height-1,int((y+.5f)*a.height/float(a.outH)));
        const bool stable=a.pixels[ry*a.width+rx].displayKind!=DISPLAY_DYNAMIC;
        if(a.turn.current) {
            a.turn.current[at]=rgba8(rgb,A);
            if(a.turn.previous && stable) turnSample(a,x,y,rx,ry,rgb,A);
            return rgba8(rgb,A);
        }
        if(a.staticFrames>1 && stable) {
            // A short hold for residual shadow / cutout shimmer. Resolve coverage with colour,
            // never spatially blur the image, and follow abrupt lighting changes immediately.
            const ushort4 p=a.still[at];
            const V old=vec(p.x,p.y,p.z)*(1.f/65535.f), delta=rgb-old;
            const float oldA=p.w*(1.f/65535.f);
            const float change=fmaxf(fabsf(A-oldA),fmaxf(maximum(delta),maximum(-delta)));
            const float t=fmaxf(1.f/min(8,a.staticFrames),smooth01((change-.10f)*4.f));
            rgb=mix3(old,rgb,t); A=oldA+(A-oldA)*t;
        }
        a.still[at]=make_ushort4(__float2uint_rn(sat(rgb.x)*65535.f),__float2uint_rn(sat(rgb.y)*65535.f),
                                 __float2uint_rn(sat(rgb.z)*65535.f),__float2uint_rn(sat(A)*65535.f));
    }
    return rgba8(rgb,A);
}
__device__ V encode3(V d) { return vec(filmEncode(d.x),filmEncode(d.y),filmEncode(d.z)); }

// If the centre missed, the denoised sample is sky. Shade just the
// covered fraction from neighbouring terrain, with its own fog and fade.
__device__ V silhouetteColor(const DisplayArgs& a,int x,int y,float night,V glow,float& alpha) {
    V sum=gray(0.f);
    float area=0.f, weights=0.f;
    for(int j=-1;j<=1;++j) for(int i=-1;i<=1;++i) {
        if(unsigned(x+i)>=unsigned(a.width) || unsigned(y+j)>=unsigned(a.height)) continue;
        const int at=(y+j)*a.width+x+i;
        if(a.compositeDepth[at]>=1e3f) continue;
        const float w=i && j?.5f:1.f, covered=w*a.albedo[at].w;
        const V lit=lookNight(finitePost(color3(a.denoised[at]))*exposureOf(a),night);
        sum=sum+mix3(encode3(lit+glow),read3(a.fog.rgb),a.pixels[at].fog)*covered;
        area+=covered;
        weights+=w;
    }
    alpha*=area/fmaxf(weights,.5f);
    return sum*(1.f/fmaxf(area,1e-6f));
}

extern "C" __global__ void display(DisplayArgs a) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    const bool inside=x<a.outW && y<a.outH;
    float alpha=0.f;
    const V c=inside?sourceColor(a,x,y,alpha):gray(0.f);
    // Exposure follows the reconstructed image (sparse 1/16 subset, centre weighted).
    // Reconstructed sky/leaf mixtures do not have the albedo of either surface.
    const bool meter=inside && a.histogram && !(x&3) && !(y&3) && (a.reflected || alpha>.95f);
    const float albedoY=meter?meterAlbedo(a,x,y):0.f;
    const bool metered=albedoY>=METER_ALBEDO_MIN;
    if(metered) {   // lanes of a warp that fall into the same bin add their weights with one atomic
        const float Y=luminance(c)*(METER_GREY/fminf(albedoY,1.f));
        const float cx=(x+.5f)/a.outW-.5f, cy=(y+.5f)/a.outH-.5f;
        const int bin=exposureBin(log2f(fmaxf(Y,1e-12f)));
        const unsigned active=__activemask(), group=__match_any_sync(active,bin);
        const unsigned centre=__ballot_sync(active,cx*cx+cy*cy<.09f)&group;   // weight 2 in the centre, else 1
        if(int((threadIdx.y*blockDim.x+threadIdx.x)&31u)==__ffs(group)-1) atomicAdd(a.histogram+bin,unsigned(__popc(group)+__popc(centre)));
    }
    if(!inside) return;
    const int at=y*a.outW+x;
    const float mean=a.exposureState?a.exposureState[1]:0.f;   // metered mean luminance (exposure pass)
    const float night=lookNightScene(mean,a.look.night);
    const V d=lookNight(c*exposureOf(a),night);
    V g=gray(0.f);
    if(a.look.bloomSum && (!a.look.bloomAny || *a.look.bloomAny))
        g=bilinear4(a.look.bloomSum,a.look.gw,a.look.gh,(x+.5f)*.5f-.5f,(y+.5f)*.5f-.5f);
    // Where vanilla's sky shows through (alpha < 1) the bloom is added over it (premultiplied: S over the sky).
    V surface=encode3(d+g);
    if(!a.dlssTex) {
        alpha=a.pixels[at].coverage;
        if(alpha>0.f && a.albedo[at].w==0.f) surface=silhouetteColor(a,x,y,night,g,alpha);
        else if(a.fog.invRange>0.f) surface=mix3(surface,read3(a.fog.rgb),a.pixels[at].fog);
    }
    a.output[at]=packPremultiplied(a,at,x,y,surface,alpha,alpha<1.f?encode3(g):gray(0.f));
    if(a.outputDepth && a.compositeDepth) {
        // Nearest first-hit depth around the render pixel shown here (3x3).
        const int rx=min(a.width-1,int((x+.5f)*a.width/float(a.outW))), ry=min(a.height-1,int((y+.5f)*a.height/float(a.outH)));
        float z=1e4f;
        for(int dy=-1;dy<=1;++dy) for(int dx=-1;dx<=1;++dx)
            z=fminf(z,a.compositeDepth[min(a.height-1,max(0,ry+dy))*a.width+min(a.width-1,max(0,rx+dx))]);
        a.outputDepth[at]=z;
    }
}

// ---------------------------------------------------------------- Bloom pyramid (light look)
// Level 0 (half display size): the part of each pixel above the bloom threshold (display-relative, 2x2 box).
// any: set when some pixel is above it (warp-aggregated); the later passes do nothing without it.
extern "C" __global__ void bloomSource(DisplayArgs a,float4* dst,int dw,int dh,unsigned* any) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x, y=blockIdx.y*blockDim.y+threadIdx.y;
    const bool inside=x<dw && y<dh;
    V sum=gray(0.f);
    if(inside) {
        const float e=exposureOf(a);
        for(int k=0;k<4;++k) {
            const int sx=min(a.outW-1,2*x+(k&1)), sy=min(a.outH-1,2*y+(k>>1));
            float alpha;
            const V c=sourceColor(a,sx,sy,alpha)*e;
            sum=sum+lookExcess(c,LOOK_SKY_THRESHOLD+(LOOK_BLOOM_THRESHOLD-LOOK_SKY_THRESHOLD)*sat(alpha));
        }
        dst[y*dw+x]=make_float4(sum.x*.25f,sum.y*.25f,sum.z*.25f,0.f);
    }
    const unsigned above=__ballot_sync(0xffffffffu,maximum(sum)>0.f);
    if(any && above && (threadIdx.x+threadIdx.y*blockDim.x)%32==unsigned(__ffs(above)-1)) atomicOr(any,1u);
}
// Next level: average of 4 bilinear taps of the finer level at (2x+.5 +- 1, 2y+.5 +- 1), i.e. the 4x4 box over finer
// texels 2x-1 .. 2x+2 (indices clamped like the taps' coordinates: identical results, 16 aligned loads).
extern "C" __global__ void bloomDown(const float4* src,int sw,int sh,float4* dst,int dw,int dh,const unsigned* any) {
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
extern "C" __global__ void bloomUp(const float4* level,const float4* coarse,int cw,int ch,float eta,float4* dst,int dw,int dh,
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

// Runs once per frame (one warp): robust mean of the 45..97th percentile in log2 space, partial adaptation (dark
// scenes stay darker than daylight), asymmetric speed (the eye-adaptation feel: stepping out of a cave the view is
// bright for a moment), and highlight protection: the 99th percentile is kept at or below 3x the white point's
// shoulder entry, so a dark centre (backlit glass) does not blow out the sunlit surroundings.
extern "C" __global__ void exposure(unsigned* bins,float* state,float ev) {
    if(threadIdx.x) return;
    if(bins[EXPOSURE_BINS+1]) state[2]=float(bins[EXPOSURE_BINS])/float(bins[EXPOSURE_BINS+1]);
    bins[EXPOSURE_BINS]=bins[EXPOSURE_BINS+1]=bins[EXPOSURE_BINS+2]=bins[EXPOSURE_BINS+3]=0u;
    float average,bright;
    const bool ok=exposureMean(bins,average,bright);
    for(int i=0;i<EXPOSURE_BINS;++i) bins[i]=0u;
    if(!ok) return;
    float target=clampf(log2f(.25f)-.70f*average+ev,-4.f,7.f);
    target=fminf(target,log2f(3.f)-bright+ev);          // highlight protection
    float now=state[0]>0.f?log2f(state[0]):target;
    if(!(now==now) || now>9.f) now=target;
    now+=(target-now)*(target>now?.035f:.07f);
    state[0]=exp2f(now);
    state[1]=exp2f(average);
}
