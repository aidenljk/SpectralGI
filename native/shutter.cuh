#pragma once
// A circular, compact point-spread function K(r) = max(0, 1 - r^2)^2. Integrate it
// analytically along the screen-space displacement during an open shutter. Motion
// redistributes optical depth, so a longer streak does not also brighten the frame.
struct ShutterKernel {
    float invWidth, axisU, axisV, length, reciprocal;
};
SG ShutterKernel shutterKernel(float du,float dv,float width) {
    const float size=sqrtf(du*du+dv*dv), scale=1.f/width;
    if(size<width*.0005f) return {scale,1.f,0.f,0.f,0.f};
    return {scale,du/size,dv/size,size*scale,width/size};
}
SG float shutterWeight(const ShutterKernel& k,float row,float column) {
    const float u=row*k.invWidth, v=column*k.invWidth;
    const float along=k.axisU*u+k.axisV*v, across=k.axisU*v-k.axisV*u;
    const float a=1.f-across*across;
    if (a<=0.f) return 0.f;
    if (k.length==0.f) {
        const float s=fmaxf(0.f,a-along*along);
        return s*s;
    }
    const float r=sqrtf(a), halfLength=k.length*.5f;
    if (fabsf(along)+r<=halfLength) return (16.f/15.f)*a*a*r*k.reciprocal;
    const float left=fmaxf(-r,along-halfLength), right=fminf(r,along+halfLength);
    if (left>=right) return 0.f;
    // Integrate the even polynomial on [mid-h,mid+h] instead of subtracting two
    // nearly equal antiderivatives when the projected motion is small.
    const float mid=.5f*(right+left), h=.5f*(right-left);
    const float mm=mid*mid, hh=h*h;
    const float avg=(a-mm)*(a-mm)+hh*(2.f*mm-(2.f/3.f)*a+.2f*hh);
    return fmaxf(0.f,avg)*(right-left)*k.reciprocal;
}
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
// The real-time display consumes the accumulation directly. Only offline export
// materialises a second, premultiplied scene-linear image.
SG F4 developedParticle(const F4* pixel) {
    const uint4 v=*reinterpret_cast<const uint4*>(pixel);
    if(!v.w) return F4{};
    const float alpha=1.f-expf(-float(v.w)*(1.f/65536.f));
    return four(vec(int(v.x),int(v.y),int(v.z))*(alpha/v.w),alpha);
}
#endif
