#pragma once
#include "rainbow.cuh"

// Backscattered sunlight from the unresolved distribution. The broad
// background is already present in the haze and weather model. Add only
// the backscattering region, fading its low-contrast tails into the sky.
namespace rainbow {
SG bool cone(V d,V s) {
    const float u=-dot3(d,s);
    return u>.24f && u<.98f;
}
SG float column(const RainOptics& rain,V d,V s,float limit,bool finite) {
    float length=fminf(1800.f,limit);
    if(d.y>0.f) length=fminf(length,rain.height/d.y);
    else if(!finite && d.y<0.f) {
        // The distant sky has no terrain depth. Continue down to sea
        // level. A finite ray always uses its actual first intersection.
        const float clearance=fmaxf(1.f,params.camera[1]-62.f);
        length=fminf(length,clearance/(-d.y));
    }
    const float start=rain.loss*rain.height/s.y;
    const float end=rain.loss*(length+fmaxf(0.f,rain.height-length*d.y)/s.y);
    const float mass=length*rain.scatter;
    const bool roofs=finite && params.waves.surface.columns;
    if(!params.sky.shadow.samples && !roofs) return mass*exponentialMean(start,end);
    // Integrate each interval analytically between visibility samples.
    // Only a camera segment is local to this particular set of roofs.
    // The directional dome can also light another point in the scene.
    const int count=finite?min(params.sky.detailed?32:8,2+int(length*.5f)):(params.sky.detailed?24:6);
    const V eye=read3(params.camera);
    float sum=0.f,a=start;
    for(int j=0;j<count;++j) {
        const float b=lerp(start,end,(j+1.f)/count);
        const V p=eye+d*(length*(j+.5f)/count);
        if(!roofs || openToRain(params.waves.surface,p))
            sum+=exponentialMean(a,b)*cloudT(p,s);
        a=b;
    }
    return sum*(mass/count);
}
SG float weight(V d,V s,float& degrees,float limit=1800.f,bool finite=false) {
    const auto& rain=params.sky.rain;
    if(!rain.table || s.y<=0.f || !cone(d,s)) return 0.f;
    degrees=acosf(-dot3(d,s))*(180.f/PI);
    const float coverage=smooth01((degrees-12.f)/16.f)*smooth01((76.f-degrees)/13.f);
    return coverage>0.f?coverage*column(rain,d,s,limit,finite):0.f;
}
SG bool intersects(V d) {
    return params.sky.rain.table && params.camera[C_UNDERWATER]<.5f && cone(d,sun());
}
// The finite foreground has the same pre-integrated RGB convention as
// the cloud and lightning contributions, including RayScene.primary.
SG V foreground(V d,float distance) {
    const V s=sun();
    float degrees=0.f;
    const float amount=weight(d,s,degrees,distance,true);
    if(!(amount>0.f)) return gray(0.f);
    const V extra=rgb(params.sky.rain,angle(degrees))*domeKey()*amount;
    if(!graphics::active(params.shaders,graphics::Sky)) return extra;
    // A sky edit can explicitly suppress the rain light. Carry only
    // its change with respect to a black, unlit column.
    graphics::Inputs in{};
    in.dir=d;
    const V zero=graphics::bound(graphics::evaluate(params.shaders,graphics::Sky,in),0.f,1.e4f);
    in.value=extra;
    return graphics::bound(graphics::evaluate(params.shaders,graphics::Sky,in),0.f,1.e4f)-zero;
}
} // namespace rainbow
