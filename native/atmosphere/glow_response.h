#pragma once
#include "../graphics_eval.cuh"
#include "../spectrum.cuh"
#include <array>
#include <cmath>

// Host only. Three basis spectra give a small linear map from the spatial
// weights to a camera-visible colour. Signed display primaries preserve
// cancellation. A separate nonnegative version drives direction sampling.
namespace airglow {
struct Response {
    std::array<GlowWeights,GLOW_HEADER> colours{};
    bool resolved{};
};
inline Response integrate(const graphics::View& view,int steps) {
    double a[2][3][3]{};
    graphics::Inputs in{};
    in.value=gray(1.f);
    for(int i=0;i<470*steps;i++) {
        in.wavelength=LAMBDA_MIN+(i+.5f)/steps;
        const V e=graphics::bound(graphics::evaluate(view,graphics::SkyBands,in),0.f,1.e4f);
        const V cie=cieXYZ(in.wavelength);
        for(int j=0;j<3;j++) for(int k=0;k<3;k++)
            a[i&1][j][k]+=double(component(cie,k))*component(e,j);
    }
    Response out{};
    out.resolved=true;
    for(int j=0;j<3;j++) {
        double total=0,error=0;
        float xyz[3];
        for(int k=0;k<3;k++) {
            const double v=a[0][j][k]+a[1][j][k];
            total+=v;
            error+=std::abs(a[0][j][k]-a[1][j][k]);
            xyz[k]=float(v/(steps*CIE_Y_INTEGRAL));
        }
        // Compare interleaved grids. An unresolved or missing basis
        // conservatively keeps stochastic wavelength sampling on screen.
        if(!(total>0 && error<=.0001*total)) out.resolved=false;
        const V colour=xyzToRgbE(read3(xyz));
        const V p=graphics::bound(colour,1.e-7f,1.e5f);
        out.colours[j]={p.x,p.y,p.z};
        out.colours[3+j]={colour.x,colour.y,colour.z};
    }
    return out;
}

inline Response response(const graphics::View& view,bool animated) {
    // A time-dependent spectrum is evaluated at each actual path
    // wavelength. Keep its per-frame projection for light sampling cheap.
    if(animated) {
        Response r=integrate(view,4);
        r.resolved=false;
        return r;
    }
    const Response coarse=integrate(view,32);
    return coarse.resolved?coarse:integrate(view,256);
}
} // namespace airglow
