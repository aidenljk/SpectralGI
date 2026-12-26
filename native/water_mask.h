#pragma once
// A tagged entity record describes a box. Vertex zero is its centre,
// vertices 1..3 the centres of three adjacent faces. The record has no
// triangles. Water hits inside the box are rejected by both backends.
namespace waterMask {
constexpr unsigned record=0x534757ffu;
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_WET __host__ __device__ inline
#else
#define SG_WET inline
#endif

struct Volume {
    F4 center;      // relative to the floating origin, squared bounding radius
    F4 axis[3];     // half-edge and its squared length
    unsigned visibility;
};
struct View {
    const Volume* boxes;
    unsigned count;

    SG_WET bool excludes(float x,float y,float z,unsigned mask) const {
        for(unsigned i=0;i<count;i++) {
            const auto& b=boxes[i];
            const float a=x-b.center.x,c=y-b.center.y,d=z-b.center.z;
            if(a*a+c*c+d*d>b.center.w || !(mask&b.visibility)) continue;
            int k=0;
            for(;k<3;k++) {
                const auto& e=b.axis[k];
                const float p=a*e.x+c*e.y+d*e.z;
                if(p>e.w || p<-e.w) break;
            }
            if(k==3) return true;
        }
        return false;
    }
};
#undef SG_WET

#if !defined(__CUDACC_RTC__) && !defined(__CUDACC__)
inline bool describe(Volume& b,const Quad& q) {
    const auto& o=q.v[0];
    if(!(o.x>=-4096 && o.x<=4096 && o.y>=-4096 && o.y<=4096 && o.z>=-4096 && o.z<=4096)) return false;
    b.center={o.x,o.y,o.z,0};
    for(int k=0;k<3;++k) {
        const auto& p=q.v[k+1];
        auto& e=b.axis[k];
        e={p.x-o.x,p.y-o.y,p.z-o.z,0.f};
        e.w=e.x*e.x+e.y*e.y+e.z*e.z;
        if(!(e.w>=1.e-6f && e.w<=1024.f)) return false;
        for(int j=0;j<k;++j) {
            const auto& f=b.axis[j];
            const float d=e.x*f.x+e.y*f.y+e.z*f.z;
            if(d*d>1.e-4f*e.w*f.w) return false;
        }
        b.center.w+=e.w;
    }
    b.center.w*=1.025f;
    return true;
}

// Water in test scenes and extension geometry may extend beyond the
// nominal 16-block section. Use the actual bounds for instance culling.
struct Bounds {
    float lo[3]{1.e30f,1.e30f,1.e30f}, hi[3]{-1.e30f,-1.e30f,-1.e30f};
    void include(const Quad& q) {
        for(auto& v:q.v) {
            const float a[]={v.x,v.y,v.z};
            for(int k=0;k<3;k++) {
                if(a[k]<lo[k]) lo[k]=a[k];
                if(a[k]>hi[k]) hi[k]=a[k];
            }
        }
    }
    bool overlaps(const Volume& b,float x,float y,float z) const {
        const auto& c=b.center;
        const float a[]={c.x-x,c.y-y,c.z-z};
        float r=0;
        for(int k=0;k<3;++k) {
            const float d=a[k]<lo[k]?lo[k]-a[k]:a[k]>hi[k]?a[k]-hi[k]:0.f;
            r+=d*d;
        }
        return r<=c.w;
    }
};
#endif
} // namespace waterMask
