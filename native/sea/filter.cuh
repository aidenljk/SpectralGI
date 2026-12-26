#pragma once
// Screen-footprint filter for distant water in the interactive renderer.
// Slopes and their second moments use the same periodic, positive filter.
namespace sea {
SG V bilinear(const F4* tile,int level,float u,float v) {
    const int size=N>>level,mask=size-1;
    // The first mip is centred on spline knots, subsequent levels on
    // groups of two, four, ... such knots.
    const float x=(u+.5f)*(float(size)/N)-.5f,z=(v+.5f)*(float(size)/N)-.5f;
    const int i=int(floorf(x)),j=int(floorf(z));
    const F4* a=tile+offset(level)+(j&mask)*size;
    const F4* b=tile+offset(level)+((j+1)&mask)*size;
    const int l=i&mask,r=(i+1)&mask;
    const V low=mix3(color3(a[l]),color3(a[r]),x-i);
    const V high=mix3(color3(b[l]),color3(b[r]),x-i);
    return mix3(low,high,z-j);
}
SG V filter(const F4* tile,float u,float v,float width,float dx,float dz,int count) {
    const float lod=clampf(log2f(fmaxf(1.f,width)),0.f,float(LOG));
    const int first=min(int(lod),LOG-1);
    V sum=gray(0.f);
    #pragma unroll 1
    for(int i=0;i<count;++i) {
        const float j=(i+.5f)/count-.5f;
        const float x=u+j*dx,z=v+j*dz;
        const V low=bilinear(tile,first,x,z),high=bilinear(tile,first+1,x,z);
        sum=sum+mix3(low,high,lod-first);
    }
    return sum*(1.f/count);
}

struct Footprint { V normal; float alpha; };
SG_OPTICAL Footprint distant(V p,V eye,float pixelSpan,const WaveField& field,float alpha) {
    V d=p-eye;
    const float dist=sqrtf(dot3(d,d));
    const float minor=dist*pixelSpan;
    const float stretch=minor/fmaxf(.01f,fabsf(d.y));
    const float dx=d.x*stretch,dz=d.z*stretch;
    // Major axis divided among taps. Clamp anisotropy at four. A
    // longer footprint is integrated by choosing a coarser mip.
    const float aspect=dist/fmaxf(.01f,fabsf(d.y));
    const int samples=aspect>2.9f?4:aspect>1.35f?2:1;
    const float span=minor*fmaxf(1.f,aspect/samples);
    float x=0.f,z=0.f,variance=0.f;
    #pragma unroll 1
    for(int i=0;i<BANDS;i++) {
        const int length=period(i);
        const float u=coordinate(p.x+field.driftX,field.cellX,length);
        const float v=coordinate(p.z+field.driftZ,field.cellZ,length);
        const float k=float(N)/length;
        const V value=filter(field.ocean.slopes+i*MIPS,u,v,span*k,dx*k,dz*k,samples);
        x+=value.x; z+=value.y;
        variance+=fmaxf(0.f,value.z-value.x*value.x-value.y*value.y);
    }
    alpha=sqrtf(alpha*alpha+.69314718f*variance);
    return {unit(vec(-x,1.f,-z)),alpha};
}
} // namespace sea
