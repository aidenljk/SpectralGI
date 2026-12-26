#pragma once
#include "optics.cuh"

// An optional closed set of arithmetic operations run on bounded, read-only inputs. The verifier
// (graphics_archive.h) proves the stack invariant and instruction extent before upload. One evaluator
// per device module: keep the interpreter's stack out of the enclosing walk's live state.
namespace graphics {
struct Inputs {
    V value, dir, position, normal, albedo, angle, uv, source;
    float roughness, metal, leaf, wavelength, depth, throughput, metalId, tag;
};

SG V bound(V v,float lo,float hi) {
    return vec(clampf(v.x,lo,hi),clampf(v.y,lo,hi),clampf(v.z,lo,hi));
}
// Curve data immediately follows its instruction. The verifier checked
// the full extent. A sample outside the measured interval is zero.
SG float curveKnot(const F4* data,int i) {
    const F4 p=data[i>>2];
    return (i&2)?((i&1)?p.w:p.z):((i&1)?p.y:p.x);
}
SG float curveAt(const F4* data,F4 spec,float x) {
    const float coordinate=(x-spec.y)/spec.z;
    if(!(coordinate>=0.f && coordinate<=spec.w-1.f)) return 0.f;
    const int i=min(int(coordinate),int(spec.w)-2);
    const float a=curveKnot(data,i), b=curveKnot(data,i+1);
    return a+(b-a)*(coordinate-i);
}
SG float ramp(float a,float b,float x) { return a==b?float(x>=a):smooth01((x-a)/(b-a)); }
SG float divide(float x,float y) { return fabsf(y)<1.e-15f?0.f:x/y; }
// Shader arithmetic stays finite. Preserve both lobes of e.g.
// exp(-pow((lambda-center)/width,2)) and the sign of odd integer powers.
// Each input was bounded to +/-1e7 before reaching this instruction.
SG float boundedPow(float x,float y) {
    if(y==0.f) return 1.f;
    if(x==0.f || (x<0.f && y!=floorf(y))) return 0.f;
    const float v=exp2f(clampf(y*log2f(fabsf(x)),-120.f,24.f));
    return x<0.f && (int(y)&1)?-v:v;
}
// Planck's spectral radiance relative to 560 nm. This is a continuous
// source shape, not RGB white balance. c2 is h*c/k in nanometre kelvin.
SG float thermal(float lambda,float kelvin) {
    if(!(kelvin>0.f && lambda>0.f)) return 0.f;
    const float u=1.438776877e7f/clampf(kelvin,1000.f,50000.f);
    const float a=u/560.f, b=u/lambda, r=560.f/lambda;
    return (r*r*r*r*r)*expf(a-b)*(1.f-expf(-a))/(1.f-expf(-b));
}
SG V flr(V p) { return vec(floorf(p.x),floorf(p.y),floorf(p.z)); }
SG float lattice(unsigned x,unsigned y,unsigned z) {
    return float(hash32(x*0xb5297a4du+y*0x68e31da4u+z*0x1b56c4e9u)>>8)*(1.f/16777216.f);
}
SG float plane(unsigned x,unsigned y,unsigned z,V t) {
    const float a=lattice(x,y,z),b=lattice(x+1,y,z),c=lattice(x,y+1,z),d=lattice(x+1,y+1,z);
    return (a+(b-a)*t.x)*(1.f-t.y)+(c+(d-c)*t.x)*t.y;
}
SG float noise3(V p) {
    V cell=flr(p), t=p-cell;
    t=t*t*(gray(3.f)-t*2.f);
    const unsigned x=int(cell.x),y=int(cell.y),z=int(cell.z);
    return plane(x,y,z,t)*(1.f-t.z)+plane(x,y,z+1,t)*t.z;
}
// Only a validated post stage may read a neighbouring pixel. The
// ordinary transport interpreter has no address or callback for it.
struct NoImage {};
SG V tap(NoImage,V) { return gray(0.f); }
SG V texel(NoImage) { return gray(0.f); }
template<class Read> struct Image {
    int w,h;
    Read read;
};
template<class Read> SG V texel(const Image<Read>& a) {
    return vec(1.f/a.w,1.f/a.h,0.f);
}
template<class Read> SG V tap(const Image<Read>& a,V uv) {
    const float x=clampf(uv.x*a.w-.5f,0.f,float(a.w-1));
    const float y=clampf(uv.y*a.h-.5f,0.f,float(a.h-1));
    const int i=int(x),j=int(y),u=min(i+1,a.w-1),v=min(j+1,a.h-1);
    const V lo=mix3(a.read(i,j),a.read(u,j),x-i);
    const V hi=mix3(a.read(i,v),a.read(u,v),x-i);
    return mix3(lo,hi,y-j);
}
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_EVAL static __device__ __noinline__
#else
#define SG_EVAL static inline
#endif
template<bool Top=false,class Raster> SG_EVAL V run(const View& g,Stage stage,const Inputs& in,Raster raster) {
    const F4* program=g.words+g.offset[stage];
    const int n=int(program->y);
    V stack[STACK];
    V head{};
    int sp=0;
    ++program;
    for(int i=0;i<n;++i) {
        const F4 w=*program++;
        const int op=int(w.x);
        V a{},b{},c{},r{};
        const int arity=operands(op);
        if constexpr(Top) {
            // In full-resolution post the previous result is usually
            // read by the very next op. Keep it in registers, spilling
            // it to the verified stack only when pushing a new leaf.
            if(arity==0) stack[sp++]=head;
            else if(arity==1) a=head;
            else if(arity==2) { b=head; a=stack[--sp]; }
            else { c=head; b=stack[--sp]; a=stack[--sp]; }
        } else {
            if(arity>=3) c=stack[--sp];
            if(arity>=2) b=stack[--sp];
            if(arity>=1) a=stack[--sp];
        }
        switch(op) {
            case Constant: r=vec(w.y,w.z,w.w); break;
            case Value: r=in.value; break;
            case Texel: r=texel(raster); break;
            case Tap: r=tap(raster,a); break;
            case ViewRay: r=in.dir; break;
            case Underwater: r=gray(in.source.x); break;
            case Moonlight: r=gray(in.source.y); break;
            case WaterPath: r=gray(in.source.z); break;
            case Curve: {
                const float x=curveAt(program,w,a.x);
                r=vec(x,a.y==a.x?x:curveAt(program,w,a.y),a.z==a.x?x:curveAt(program,w,a.z));
                program+=(int(w.w)+3)/4;
                break;
            }
            case Source: r=in.source; break;
            case MetalId: r=gray(in.metalId); break;
            case MaterialTag: r=gray(in.tag); break;
            case Blackbody: r=gray(thermal(in.wavelength,a.x)); break;
            case Time: r=gray(g.weather.x); break;
            case Sun: r=color3(g.sun); break;
            case Daylight: r=gray(g.sun.w); break;
            case Rain: r=gray(g.weather.y); break;
            case Thunder: r=gray(g.weather.z); break;
            case Wetness: r=gray(g.weather.w); break;
            case Wind: r=color3(g.wind); break;
            case Dir: r=in.dir; break;
            case Position: r=in.position; break;
            case ShadingNormal: r=in.normal; break;
            case BaseColor: r=in.albedo; break;
            case Rough: r=gray(in.roughness); break;
            case Metal: r=gray(in.metal); break;
            case Leaf: r=gray(in.leaf); break;
            case Angle: r=in.angle; break;
            case Lambda: r=gray(in.wavelength); break;
            case Depth: r=gray(in.depth); break;
            case Throughput: r=gray(in.throughput); break;
            case Uv: r=in.uv; break;
            case Neg: r=-a; break;
            case Sin: r=vec(sinf(a.x),sinf(a.y),sinf(a.z)); break;
            case Cos: r=vec(cosf(a.x),cosf(a.y),cosf(a.z)); break;
            case Abs: r=vec(fabsf(a.x),fabsf(a.y),fabsf(a.z)); break;
            case Sqrt: r=vec(sqrtf(fmaxf(0.f,a.x)),sqrtf(fmaxf(0.f,a.y)),sqrtf(fmaxf(0.f,a.z))); break;
            case Saturate: r=bound(a,0.f,1.f); break;
            case Exp: a=bound(a,-80.f,17.f); r=vec(expf(a.x),expf(a.y),expf(a.z)); break;
            case Log: a=bound(a,1.e-15f,1.e7f); r=vec(logf(a.x),logf(a.y),logf(a.z)); break;
            case Floor: r=flr(a); break;
            case Fract: r=a-flr(a); break;
            case Length: r=gray(sqrtf(dot3(a,a))); break;
            case Normalize: r=unit(a); break;
            case Luma: r=gray(luminance(a)); break;
            case Noise: r=gray(noise3(a)); break;
            case Swizzle: r=vec(component(a,int(w.y)),component(a,int(w.z)),component(a,int(w.w))); break;
            case Add: r=a+b; break;
            case Sub: r=a-b; break;
            case Mul: r=a*b; break;
            case Div: r=vec(divide(a.x,b.x),divide(a.y,b.y),divide(a.z,b.z)); break;
            case Min: r=vec(fminf(a.x,b.x),fminf(a.y,b.y),fminf(a.z,b.z)); break;
            case Max: r=vec(fmaxf(a.x,b.x),fmaxf(a.y,b.y),fmaxf(a.z,b.z)); break;
            case Pow: r=vec(boundedPow(a.x,b.x),boundedPow(a.y,b.y),boundedPow(a.z,b.z)); break;
            case Dot: r=gray(dot3(a,b)); break;
            case Cross: r=cross3(a,b); break;
            case Step: r=vec(b.x>=a.x,b.y>=a.y,b.z>=a.z); break;
            case Vec3: r=vec(a.x,b.x,c.x); break;
            case Mix: r=a+(b-a)*c; break;
            case Clamp: r=vec(clampf(a.x,b.x,c.x),clampf(a.y,b.y,c.y),clampf(a.z,b.z,c.z)); break;
            case Smoothstep: r=vec(ramp(a.x,b.x,c.x),ramp(a.y,b.y,c.y),ramp(a.z,b.z,c.z)); break;
        }
        if constexpr(Top) head=bound(r,-1.e7f,1.e7f);
        else stack[sp++]=bound(r,-1.e7f,1.e7f);
    }
    if constexpr(Top) return head;
    else return stack[0];
}
#undef SG_EVAL
SG V evaluate(const View& g,Stage stage,const Inputs& in) {
    return run(g,stage,in,NoImage{});
}
SG bool active(const View& g,Stage s) {
    return (g.mask&(WalkMask|DomeStages|ParticleStages|bit(Post))&bit(s))!=0;
}
template<class Read> SG V grade(const View& g,const PostView& camera,V color,int x,int y,int w,int h,
                                Read read,bool keepSigned=false,const float* water=nullptr) {
    if (!active(g,Post)) return color;
    const F4* post=g.words+g.offset[Post];
    if(post->y==1.f && post[1].x==Value) return bound(color,keepSigned?-1.e4f:0.f,1.e4f);
    Inputs in{};
    in.value=color;
    in.uv=vec((x+.5f)/w,(y+.5f)/h,0.f);
    in.dir=unit(color3(camera.forward)+color3(camera.horizontal)*(2.f*in.uv.x-1.f)+
                color3(camera.vertical)*(2.f*in.uv.y-1.f));
    in.source=vec(camera.immersed,camera.moon,water?water[y*w+x]:-1.f);
    return bound(run<true>(g,Post,in,Image<Read>{w,h,read}),keepSigned?-1.e4f:0.f,1.e4f);
}
SG float survival(const View& g,float q,float beta,int depth) {
    if (!active(g,Roulette) || !(q>0.f)) return q;
    Inputs in{};
    in.value=gray(q);
    in.depth=float(depth);
    in.throughput=beta;
    // Retain support and a nonzero termination probability in closed, perfectly reflecting scenes.
    return clampf(evaluate(g,Roulette,in).x,.05f,.98f);
}
} // namespace graphics
