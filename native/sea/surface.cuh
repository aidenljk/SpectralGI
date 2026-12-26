#pragma once
// Operations shared by RGB traversal, spectral traversal and Embree.
// Each patch is a spline of one scalar field. Its first and second
// derivatives are used directly in refraction and manifold inversion.
namespace sea {
struct Jet {
    float value,x,z,xx,xz,zz;
};
SG float local(float x,int origin,int period) {
    // Reduce the integer world origin before adding its fractional part.
    const float v=x+float(origin%period);
    return v-floorf(v/period)*period;
}
SG float coordinate(float x,int origin,int length) {
    return local(x,origin,length)*(float(N)/length);
}

template<bool D>
SG Jet sample(const float* h,float x,float z,float rate) {
    const int i=int(floorf(x)),j=int(floorf(z));
    const auto a=rippleBasis(x-i),b=rippleBasis(z-j);
    h+=(j&(N-1))*STRIDE+(i&(N-1));
    Jet v{};
    #pragma unroll
    for(int k=0;k<4;k++) {
        float t=0.f,r=0.f,q=0.f;
        #pragma unroll
        for(int l=0;l<4;l++) {
            const float H=h[k*STRIDE+l];
            t+=H*a.b[l]; r+=H*a.d[l];
            if constexpr(D) q+=H*a.dd[l];
        }
        v.value+=t*b.b[k]; v.x+=r*b.b[k]; v.z+=t*b.d[k];
        if constexpr(D) {
            v.xx+=q*b.b[k]; v.xz+=r*b.d[k]; v.zz+=t*b.dd[k];
        }
    }
    v.x*=rate; v.z*=rate;
    if constexpr(D) {
        v.xx*=rate*rate; v.xz*=rate*rate; v.zz*=rate*rate;
    }
    return v;
}

SG V transition(float t) {
    const float r=t*(1.f-t);
    return vec(t*t*t*(10.f+t*(6.f*t-15.f)),30.f*r*r,60.f*r*(1.f-2.f*t));
}
SG Jet exposure(const SurfaceGrid& g,V p) {
    if(!g.columns) return {1.f,0.f,0.f,0.f,0.f,0.f};
    const float x=p.x-g.x-.5f,z=p.z-g.z-.5f;
    const int i=int(floorf(x)),j=int(floorf(z));
    if(unsigned(i)>=unsigned(g.width-1) || unsigned(j)>=unsigned(g.height-1)) return {1.f,0.f,0.f,0.f,0.f,0.f};
    const auto* cell=g.columns+j*g.width+i;
    const float a=cell[0].fetch,b=cell[1].fetch,c=cell[g.width].fetch,d=cell[g.width+1].fetch;
    const V u=transition(x-i),v=transition(z-j);
    const float q=d-c-b+a;
    const float tx=b-a+q*v.x,tz=c-a+q*u.x;
    return {a+u.x*tx+v.x*(c-a),u.y*tx,v.y*tz,u.z*tx,u.y*v.y*q,v.z*tz};
}
SG float shelter(int band) { return band==0?.94f:band==1?.76f:.42f; }

// Freeboard is limited by the volume of the water block. The second
// derivative vanishes where the shoulder joins the linear part.
SG float freeboard(float value) {
    const float u=fmaxf((fabsf(value)-.064f)/.045f,0.f);
    return u==0.f?value:copysignf(.064f+.045f*u*rsqrtf(1.f+u*u),value);
}
template<bool D>
SG void constrain(Jet& v) {
    const float u=(fabsf(v.value)-.064f)/.045f;
    if(u<=0.f) return;
    const float inv=rsqrtf(1.f+u*u),first=inv*inv*inv;
    if constexpr(D) {
        const float second=(-3.f/.045f)*copysignf(u,v.value)*first*inv*inv;
        v.xx=v.xx*first+v.x*v.x*second;
        v.xz=v.xz*first+v.x*v.z*second;
        v.zz=v.zz*first+v.z*v.z*second;
    }
    v.x*=first; v.z*=first;
    v.value=copysignf(.064f+.045f*u*inv,v.value);
}

template<bool D,bool Mesh=false>
SG_OPTICAL Jet surface(V p,const WaveField& field) {
    Jet sum{};
    const Jet e=exposure(field.surface,p);
    // Three constant periods fold to fixed offsets in transmitted
    // camera continuations. Keep the larger walk modules compact.
#ifdef SG_TRANSMIT
    #pragma unroll
#else
    #pragma unroll 1
#endif
    for(int band=0;band<BANDS;band++) {
        const int length=period(band);
        const float u=coordinate(p.x+field.driftX,field.cellX,length);
        const float v=coordinate(p.z+field.driftZ,field.cellZ,length);
        const int layer=Mesh && band==BANDS-1?BANDS:band;
        const Jet t=sample<D>(field.ocean.height+layer*PADDED,u,v,float(N)/length);
        const float depth=shelter(band),amount=1.f-depth*(1.f-e.value);
        sum.value+=t.value*amount;
        if constexpr (!Mesh) {
            // Product rule matters at the boundary of a cove. A slope
            // attenuated after differentiation is not a height gradient.
            sum.x+=amount*t.x+depth*e.x*t.value;
            sum.z+=amount*t.z+depth*e.z*t.value;
            if constexpr (D) {
                sum.xx+=amount*t.xx+depth*(2.f*t.x*e.x+t.value*e.xx);
                sum.xz+=amount*t.xz+depth*(t.x*e.z+t.z*e.x+t.value*e.xz);
                sum.zz+=amount*t.zz+depth*(2.f*t.z*e.z+t.value*e.zz);
            }
        }
    }
    if constexpr (!Mesh) constrain<D>(sum);
    return sum;
}
} // namespace sea
