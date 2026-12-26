#pragma once
// Camera-only RGB approximation for a smooth water interface. Near the
// mirror direction the apparent solar disc can be wider than the entire
// capillary highlight. Convolve in the tangent plane of the half vector.
// Neither the spectral BRDF nor the light-sampling density changes.
namespace waterGlint {
constexpr float Alpha=.0025f, Alpha2=Alpha*Alpha;

struct Mean { float density,along,across; };

// Average of 1/(1+x^2+y^2)^2 over an ellipse with squared centre
// coordinates X,Y and squared radii A,B (A<=B). The divergence of
// (x,y)/(2*(1+x^2+y^2)) gives the integrand. Reducing the boundary
// integral gives the positive root 1/t + X/(t+A) + Y/(t+B) = 1.
// The first moments give the displacement towards the mirror, as a
// fraction of each offset. Use these for the single visibility test.
SG Mean average(float X,float Y,float A,float B) {
    // Start above the root. First solve for Y=0, then combine the
    // first two fractions at their minimum equivalent shift. Evaluate
    // each quadratic without subtracting nearly equal positive roots.
    const float p=1.f+X-A;
    const float r=sqrtf(p*p+4.f*A);
    const float c=p>=0.f?.5f*(p+r):2.f*A/(r-p);
    const float d=Y-B, delta=c-d, f=4.f*(1.f+X)*Y;
    float t=fmaxf(c,d)+.5f*f/fmaxf(1.e-10f,sqrtf(delta*delta+f)+fabsf(delta));
    // Newton on t-1-Xt/(t+A)-Yt/(t+B), convex above its root. A
    // solar-size light needs one refinement, a large moon up to three.
    const int steps=A<=1.f?1:(A<6.f?2:3);
    #pragma unroll 1
    for(int i=0;i<steps;++i) {
        const float ax=1.f/(t+A),ay=1.f/(t+B);
        const float u=X*ax,v=Y*ay;
        const float g=1.f+t*t*(u*ax+v*ay);
        t=fmaxf(1.f,t*g/fmaxf(1.e-8f,g-(1.f+t*(u+v-1.f))));
    }
    const float u=1.f/(t+A),v=1.f/(t+B);
    return {rsqrtf((t+A)*(t+B))/(1.f+t*t*(X*u*u+Y*v*v)),A*u,B*v};
}

struct Glint { V direction; float power; };

SG Glint disc(V n,V v,V mirror,V l,float om,float fresnel) {
    const float nv=dot3(n,v),nl=dot3(n,l);
    if(!(nl>0.f && nv>0.f)) return {l,0.f};
    const V q=v+l;
    const float fourMu2=fmaxf(1.e-12f,dot3(q,q));
    const V h=q*rsqrtf(fourMu2);
    // A dot product rounded to 1 can move this narrow GGX peak by
    // several percent. Resolve the offset via the cross product.
    const V nh=cross3(n,h);
    const float total=dot3(nh,nh)*(1.f/Alpha2-1.f);
    const float gain=fresnel*smithVis(nl,nv,Alpha2)*nl*(1.f/(PI*Alpha2));
    // The differential of normalize(v+l) scales the in-plane angular
    // radius by 1/2, and the orthogonal radius by 1/(2 v.h).
    const float A=om*(.5f/Alpha2),B=4.f*A/fmaxf(1.e-6f,fourMu2);
    if(total>1024.f*B || om<=0.f) return {l,gain/((1.f+total)*(1.f+total))};
    const V across=unit(cross3(v,l));
    const float a=dot3(nh,across);
    const float X=fminf(total,a*a*(1.f/Alpha2-1.f));
    const Mean m=average(X,total-X,A,B);
    const V delta=mirror-l;
    const V shift=delta*m.along+across*((m.across-m.along)*dot3(delta,across));
    return {unit(l+shift),gain*m.density};
}

#if defined(SPECTRALGI_OPTIX)
static __device__ __noinline__
#else
SG
#endif
Glint moon(V n,V v,V mirror,V axis,float om,float fresnel,const LunarDisc& profile) {
    // Each patch has its own flux, offset and second moment. Aggregate
    // before roulette, so even a fine crescent needs only one ray.
    const float* data=profile.values+MOON_SIDE*MOON_SIDE;
    V sum=gray(0.f);
    float energy=0.f;
    #pragma unroll 1
    for(int i=0;i<MOON_CAPS;++i) {
        const float* p=data+4*i;
        if(!(p[3]>0.f)) continue;
        const V offset=color3(profile.east)*p[0]+color3(profile.north)*p[1];
        const float q=om*dot3(offset,offset);
        const V l=axis*(1.f-q)+offset*sqrtf(om*(2.f-q));
        const Glint g=disc(n,v,mirror,l,om*p[2],fresnel);
        const float power=g.power*p[3];
        sum=sum+g.direction*power;
        energy+=power;
    }
    return {energy>1.e-10f?unit(sum):axis,energy};
}

SG Glint evaluate(V n,V v,V mirror,V axis,float om,float fresnel,const LunarDisc& profile) {
    const V delta=mirror-axis;
    if(profile.caps==MOON_CAPS && profile.values && dot3(delta,delta)<512.f*om)
        return moon(n,v,mirror,axis,om,fresnel,profile);
    return disc(n,v,mirror,axis,om,fresnel);
}
} // namespace waterGlint
