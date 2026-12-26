#pragma once
// Line integral of the normalized Schlick phase times softened inverse-square
// falloff. t is signed distance to closest approach, b is impact parameter,
// s runs from the eye to the first surface. The phase has unit spherical
// average, since each quadrature point already includes the 1/(4*pi).
//
//   u = atan2(b, t-s), mu = cos(u), ds / r^2 = du / b
//   P(mu) = (1-k^2)/(1-k*mu)^2
// An antiderivative in u is
//   atan2(sqrt(1-k^2) sin(u),cos(u)-k)/sqrt(1-k^2) + k sin(u)/(1-k cos(u)).
// Form the difference as a single angle. A near wall in front of distant
// lightning must not turn the difference of two close angles into bands.
SG float strokeIntegral(float t,float b,float limit,float k,float attenuation) {
    const float end=t-limit;
    const float a=sqrtf(b*b+t*t),c=sqrtf(b*b+end*end);
    const float delta=limit*((t+end)/(a+c)); // a-c
    const float h=sqrtf(1.f-k*k),y=h*b;
    const float angle=atan2f(y*(limit-k*delta),y*y+(t-k*a)*(end-k*c));
    const float phase=angle/(h*b)+k*(delta-k*limit)/((a-k*t)*(c-k*end));
    // The minimum optical distance a bounds the two legs from the channel
    // to a scattering event and back to the camera. Keep that leading
    // exponential outside the angular integral for both rendering modes.
    return fmaxf(0.f,phase)*expf(-attenuation*a);
}
