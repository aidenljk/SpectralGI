#pragma once
// Angular coordinates for the cloud phase tables. Preserve the
// solar disc, the cloudbow and the glory with finer spacing near the
// two poles than at intermediate scattering angles.
namespace cloudDrops {
constexpr int angles=1185, wavelengths=95, profiles=3;
constexpr double effective[profiles]={6.,10.,14.}; // area-weighted radius in micrometres
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
constexpr float position(float degrees) {
    return degrees<=4.f?degrees*32.f:
           degrees<=16.f?128.f+(degrees-4.f)*8.f:
           degrees<=128.f?224.f+(degrees-16.f)*4.f:
           degrees<=176.f?672.f+(degrees-128.f)*8.f:
                            1056.f+(degrees-176.f)*32.f;
}
// The ice profile uses the same number of knots. Resolve dispersion
// around both the 60-degree and 90-degree prism caustics.
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
constexpr float icePosition(float d) {
    return d<=4.f?d*32.f:
           d<=18.f?128.f+(d-4.f)*4.f:
           d<=26.f?184.f+(d-18.f)*32.f:
           d<=40.f?440.f+(d-26.f)*4.f:
           d<=50.f?496.f+(d-40.f)*16.f:
           d<=178.f?656.f+(d-50.f)*4.f:
                    1168.f+(d-178.f)*8.f;
}
// Denser wavelength knots where the dispersion of ice is greatest.
// The inverse is also used at knots -1 and 95 for end basis functions.
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
constexpr float iceBand(float nm) {
    return nm<=480.f?(nm-360.f)*.4f:
           nm<=590.f?48.f+(nm-480.f)*.2f:70.f+(nm-590.f)*.1f;
}
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
constexpr float iceWavelength(int k) {
    return k<=48?360.f+k*2.5f:k<=70?480.f+(k-48)*5.f:590.f+(k-70)*10.f;
}
#if !defined(__CUDACC_RTC__)
constexpr double iceDegrees(int i) {
    return i<=128?i/32.:
           i<=184?4.+(i-128)/4.:
           i<=440?18.+(i-184)/32.:
           i<=496?26.+(i-440)/4.:
           i<=656?40.+(i-496)/16.:
           i<=1168?50.+(i-656)/4.:
                    178.+(i-1168)/8.;
}
constexpr double degrees(int i) {
    return i<=128?i/32.:
           i<=224?4.+(i-128)/8.:
           i<=672?16.+(i-224)/4.:
           i<=1056?128.+(i-672)/8.:
                   176.+(i-1056)/32.;
}
#endif
} // namespace cloudDrops
