#pragma once
// Uniform cubic B-spline weights, first and second derivatives with
// respect to the cell coordinate. C2 continuity matters for the optical
// inverse and the manifold Jacobian as well as for the visible normal.
struct RippleBasis { float b[4],d[4],dd[4]; };
SG RippleBasis rippleBasis(float t) {
    const float u=1.f-t;
    return {{u*u*u/6.f,(4.f-6.f*t*t+3.f*t*t*t)/6.f,(4.f-6.f*u*u+3.f*u*u*u)/6.f,t*t*t/6.f},
            {-.5f*u*u,.5f*t*(3.f*t-4.f),.5f*u*(4.f-3.f*u),.5f*t*t},
            {u,3.f*t-2.f,3.f*u-2.f,t}};
}
template<bool D,bool Height=false>
SG_OPTICAL float rippleSlopes(Slopes& s,V p,const ImpulseTile* tiles,int count) {
    float height=0.f;
    constexpr int N=RIPPLE_N;
    for(int j=0;j<count;j++) {
        const auto& patch=tiles[j];
        if(fabsf(p.y-patch.level)>.62f) continue;
        const float R=patch.rate;
        const float x=(p.x-patch.left)*R-.5f,z=(p.z-patch.top)*R-.5f;
        if(x<1.f || x>=N-2 || z<1.f || z>=N-2) continue;
        // The ghost samples on a dry bank belong to this pool only.
        // In particular a second pool can touch its shore diagonally.
        const int bx=int(p.x-patch.left),bz=int(p.z-patch.top);
        if(!(patch.wet[bz]&(1u<<bx))) continue;
        const int ix=int(x), iz=int(z);
        const auto a=rippleBasis(x-ix),b=rippleBasis(z-iz);
        const float* h=patch.height+(iz-1)*N+(ix-1);
        float dx=0.f,dz=0.f,dxx=0.f,dxz=0.f,dzz=0.f;
        #pragma unroll
        for(int l=0;l<4;l++) {
            float v=0.f,d=0.f,q=0.f;
            #pragma unroll
            for(int k=0;k<4;k++) {
                const float t=h[l*N+k];
                v+=a.b[k]*t;
                d+=a.d[k]*t;
                if constexpr (D) q+=a.dd[k]*t;
            }
            if constexpr (Height) height+=v*b.b[l];
            dx+=d*b.b[l]; dz+=v*b.d[l];
            if constexpr (D) {
                dxx+=q*b.b[l]; dxz+=d*b.d[l]; dzz+=v*b.dd[l];
            }
        }
        s.x+=R*dx; s.z+=R*dz;
        if constexpr (D) {
            s.xx+=R*R*dxx;
            s.xz+=R*R*dxz;
            s.zx+=R*R*dxz;
            s.zz+=R*R*dzz;
        }
    }
    return height;
}
