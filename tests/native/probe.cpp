// Numeric probes for the review-3 fixes, on the CPU build of the shared device code (the same headers the DLL's CPU
// workers compile). MinGW: g++ -std=c++17 -O2 -DNOMINMAX -D_WIN32_WINNT=0x0A00 -static probe.cpp -o probe.exe
#include "../../native/offline.cpp"
#include "../../native/diffusion_graph.h"
#include <cstdio>
#include <cstdlib>

using namespace offline;
#include "../../native/live/fog.cuh"

static int failures = 0;
static void check(bool ok, const char* what) { std::printf("%s  %s\n", ok ? "PASS" : "FAIL", what); if (!ok) ++failures; }

static Wavelengths single(float l) {
    Wavelengths w{};
    for (int i = 0; i < NW; ++i) { w.l[i] = l; w.pdf[i] = 1.f; }
    return w;
}

// 1. Hemispherical reflectance per wavelength of a passive red material (review section 1).
static void passivity(const std::vector<float>& table) {
    Bsdf m{};
    m.diffuse = vec(.9f, 0.f, 0.f); m.f0 = gray(.04f); m.alpha = .25f; m.layer = {};
    m.ns = m.ng = vec(0.f, 0.f, 1.f);
    const V wo = vec(0.f, 0.f, 1.f);
    m.pSpec = specularProbability(m.diffuse, m.f0, 1.f);
    float worstNew = 0.f, worstOld = 0.f, at = 0.f;
    for (float l = 380.f; l <= 780.f; l += 20.f) {
        const Wavelengths w = single(l);
        double newSum = 0, oldSum = 0;
        const int N = 600;
        for (int i = 0; i < N; ++i) for (int j = 0; j < N; ++j) {
            const float u = (i + .5f) / N, phi = 2.f * PI * (j + .5f) / N, s = std::sqrt(std::max(0.f, 1.f - u * u));
            const V wi = vec(s * std::cos(phi), s * std::sin(phi), u);
            const SP v = bsdfSpectrum(m, evalBsdfParts(m, wo, wi), w);
            const SP o = unboundedSpectrum(table.data(), evalBsdf(m, wo, wi).value, w);   // the old RGB-then-upsample model
            newSum += v.v[0]; oldSum += o.v[0];
        }
        const double dw = 2.0 * PI / (double(N) * N);       // u uniform in [0,1], phi in [0, 2 pi]: d omega = du dphi
        newSum *= dw; oldSum *= dw;
        if (newSum > worstNew) { worstNew = float(newSum); at = l; }
        worstOld = std::max(worstOld, float(oldSum));
    }
    std::printf("      max hemispherical reflectance over 380..780 nm: per-wavelength BSDF %.4f (at %.0f nm), old upsampled RGB %.4f\n",
                worstNew, at, worstOld);
    check(worstNew <= 1.f, "spectral BSDF is passive at every wavelength (red diffuse .9, F0 .04, alpha .25)");
}

// 2. Both ends of a connection evaluate one function with an 11.54 degree shading normal (review section 2).
static void normals() {
    Surface s{};
    s.ng = vec(0.f, 0.f, 1.f); s.ns = vec(.2f, 0.f, .9797959f);
    s.albedo = gray(.6f); s.f0 = gray(.04f); s.alpha = .3f;
    const Wavelengths w = single(550.f);
    // the review's pair (the light direction is below the shading hemisphere: 0 at both ends now, was 0 vs 0.0607),
    // and a pair where both ends are non-zero, from the camera side and from the other side of the shading normal
    const V toCamera[3] = {vec(0.f, 0.f, 1.f), vec(0.f, 0.f, 1.f), vec(-.6f, 0.f, .8f)};
    const V toLight[3] = {vec(-.9949874f, 0.f, .1f), vec(-.6f, 0.f, .8f), vec(.3f, .4f, .866f)};
    bool ok = true;
    for (int k = 0; k < 3; ++k) {
        Scatter cam{}; cam.medium = false; cam.wo = toCamera[k]; cam.bsdf = makeBsdfRaw(s, toCamera[k], 0);
        Scatter light{}; light.medium = false; light.wo = unit(toLight[k]); light.bsdf = makeBsdfRaw(s, unit(toLight[k]), 0);
        const float radiance = bidir::evalDirS(cam, toCamera[k], unit(toLight[k]), w).value.v[0];   // f(cam, light) |ns.light|
        const float importance = bidir::importanceS(light, toCamera[k], w).v[0];                   // f |ns.light| |ng.cam| / |ng.light|
        const float expected = radiance * std::fabs(dot3(s.ng, toCamera[k])) / std::fabs(dot3(s.ng, unit(toLight[k])));
        std::printf("      pair %d: camera-end kernel %.6f, light-end importance %.6f, expected importance %.6f\n", k, radiance, importance, expected);
        ok &= std::fabs(importance - expected) <= 1e-5f * std::max(1.f, expected);
        if (k > 0) ok &= radiance > 0.f;
    }
    check(ok, "camera and light end agree (shading normal kept, fallback per evaluation)");
}

// 3. Importance through a wavy water surface carries the shading-normal adjoint (review section 3).
static void waterAdjoint() {
    const V Ns = unit(vec(-.00241034f, .999961f, -.0085146f)), Ng = vec(0.f, 1.f, 0.f);
    const float c = .02f;
    const V wo = vec(-std::sqrt(1.f - c * c), c, 0.f);                // toward the light, wo.Ng = 0.02 (review's case)
    const V wi = Ns * (2.f * dot3(wo, Ns)) - wo;                        // mirror about the wave normal
    bidir::State st{}; st.light = true; st.d = -wo; st.beta = sp(1.f); st.w = single(550.f); st.len = 1;
    bidir::Hitinfo hi{}; hi.film = false; hi.sf.ng = Ng; hi.sf.point = gray(0.f);
    // Both directions are in the unchanged interior. Here the projected
    // Jacobian must reduce to the usual shading-normal cosine ratio.
    check(waveFrame::ordinary(wo, Ng, Ns) && waveFrame::ordinary(wi, Ng, Ns),
          "review pair lies outside the horizon map");
    hi.side = InterfaceSide{Ns, true, true};
    hi.f.fresnel = 1.f; hi.f.reflected = wi; hi.b = Boundary{0u, 3u, Media{3u, 0u}};
    bidir::Rng rng{7u};
    bidir::NoSplit split;
    bidir::specularEvent(st, hi, rng, split);
    const float expected = std::fabs(dot3(wo, Ns)) * std::fabs(dot3(wi, Ng)) / (std::fabs(dot3(wo, Ng)) * std::fabs(dot3(wi, Ns)));
    std::printf("      wi.Ng %.5f, light-path factor %.5f (expected %.5f), camera path factor 1\n", dot3(wi, Ng), st.beta.v[0], expected);
    check(std::fabs(st.beta.v[0] - expected) < 1e-4f && expected > 1.2f, "grazing water reflection: importance gets |wo.Ns||wi.Ng|/(|wo.Ng||wi.Ns|)");
}

// 4. A haze vertex outside the scene's bounding sphere lies on the sun's emission disc (review section 5).
static void sunDisc() {
    cpuOffline.volumes = 1; params.camera[C_HAZE] = .02f; params.camera[15] = 1.f; params.camera[17] = 1.f;
    for (int i = 0; i < 3; ++i) params.camera[i] = 0.f;
    const float R = 2.74937129f;
    const bidir::Lights L = bidir::makeLights(gray(0.f), R);
    const V Vtx = vec(12.7493734f, 0.f, 0.f);
    const float axisDistance = std::sqrt(Vtx.x * Vtx.x + Vtx.z * Vtx.z);   // sun straight up: distance to the axis
    std::printf("      disc radius %.2f, vertex distance from the sun axis %.2f (scene radius %.2f)\n", L.radius, axisDistance, R);
    check(L.radius > axisDistance, "sun -> air scattering vertex -> camera is reachable by light tracing");
    float a, b; mediumSpan(0u, gray(0.f), vec(1.f, 0.f, 0.f), 1e30f, true, a, b);
    check(a == 0.f && std::fabs(b - HAZE_RANGE) < 1e-3f, "haze is the sphere of 96 blocks around the camera");
    params.camera[C_HAZE] = 0.f;
}

// 5. Fog candidate beyond the haze sphere is not hidden by an expired haze candidate (review section 7).
static void fogCompetition() {
    cpuOffline.volumes = 1; cpuOffline.fogDensity = .01f; cpuOffline.fogHeight = 1000.f; cpuOffline.fogFalloff = 8.f;
    params.camera[C_HAZE] = .001f;
    const Wavelengths w = single(550.f);
    const MediumSpec ms = mediumSpectral(0u, w);
    int fog = 0, haze = 0, escape = 0; const int N = 200000;
    for (int i = 0; i < N; ++i) {
        bidir::Rng rng{hash32(unsigned(i) * 2654435761u + 1u)};
        SP beta = sp(1.f);
        const FreeFlight f = freeFlight(ms, 0u, gray(0.f), vec(1.f, 0.f, 0.f), false, 0.f, beta, w, rng);
        if (!f.medium) ++escape; else if (f.fog) ++fog; else ++haze;
    }
    // expected: haze scatters in [0, 96] with sigma_h; fog (uniform below its top) everywhere in [0, 512]
    const double sh = ms.sigmaS.v[0], sf = .01;
    const double pEscape = std::exp(-sh * 96.0 - sf * 512.0);
    std::printf("      escape %.4f (expected %.4f), fog %.4f, haze %.4f\n", double(escape) / N, pEscape, double(fog) / N, double(haze) / N);
    check(std::fabs(double(escape) / N - pEscape) < 4.0 * std::sqrt(pEscape * (1 - pEscape) / N) + 1e-4, "free flight: escape probability of haze + fog");
    cpuOffline.fogDensity = 0.f; params.camera[C_HAZE] = 0.f;
}

// Three processes compete for the first collision in air. Each
// density includes the survival of both other processes.
static void sprayCompetition() {
    const MistNode kernels[]={{1,0,0,.52f,1,1,1,0},{1.6f,0,0,.25f,1,1,1,0}};
    params.waves.mist={kernels,2};
    cpuOffline.volumes=1;
    cpuOffline.fogDensity=.11f; cpuOffline.fogHeight=100.f; cpuOffline.fogFalloff=6.f;
    params.camera[C_HAZE]=.21f;
    const Wavelengths w=single(550.f);
    const MediumSpec ms=mediumSpectral(0u,w);
    const V o=gray(0.f),d=vec(1,0,0);
    constexpr int count=500000,resolution=2048;
    constexpr float end=3.f;
    int got[4]={};
    for(int i=0;i<count;++i) {
        bidir::Rng rng{hash32(unsigned(i)*2654435761u+1u)};
        SP beta=sp(1.f);
        const FreeFlight f=freeFlight(ms,0u,o,d,true,end,beta,w,rng);
        ++got[!f.medium?0:f.local?3:f.fog?2:1];
    }
    double expect[4]={std::exp(-double(ms.sigmaS.v[0]+.11f)*end-(.52+.25)*16/15)};
    for(int i=0;i<resolution;++i) {
        const float t=end*(i+.5f)/resolution;
        const auto pdf=flightPdf(ms,0u,o,d,true,end,sp(1.f),w,t);
        expect[1]+=pdf.medium*end/resolution;
        expect[2]+=pdf.layer*end/resolution;
        expect[3]+=pdf.local*end/resolution;
    }
    check(std::abs(expect[0]+expect[1]+expect[2]+expect[3]-1)<1.e-5,
          "escape, haze, layer and droplet densities integrate to one");
    bool ok=true;
    for(int k=0;k<4;++k) {
        double p=double(got[k])/count;
        std::printf("      component %d sampled %.6f integral %.6f\n",k,p,expect[k]);
        ok &= std::abs(p-expect[k])<.0035;
    }
    check(ok,"free flight: simultaneous haze, fog, overlapping spray and escape densities");
    cpuOffline.volumes=0;
    check(fogDepth(o,d,0,end)==0.f,"volumes off skips fog and spray");
    // The geometry is confined to one block. The only fog volume is
    // far beyond the old emission disk, off-axis and above the camera.
    cpuOffline.fogDensity=0; params.camera[C_HAZE]=0;
    const MistNode outside{400,300,0,.02f,.2f,.25f,.5f,0};
    params.waves.mist={&outside,1};
    const auto small=bidir::makeLights(o,1.f);
    cpuOffline.volumes=1;
    const auto big=bidir::makeLights(o,1.f);
    check(small.radius<100.f && big.radius>=505.f && big.radius<525.f,
          "only participating droplets enlarge the directional emission disk");
    params.waves.mist={};
    cpuOffline.volumes=1; cpuOffline.fogDensity=0; params.camera[C_HAZE]=0;
}

// The glass/water split accounts for no collision separately. Sample
// the complementary event. Integrate each marked density independently.
static void conditionedFlight() {
    const V o=gray(0.f),d=vec(1,0,0);
    constexpr int bins=32, resolution=bins*256, N=1<<19;
    constexpr float end=3.f;
    params.camera[C_FOG_Y]=12;
    params.camera[C_FOG_SCALE]=3;
    params.camera[C_FOG_G]=.3f;
    unsigned seed=801;
    for(float scale:{0.f,1.e-6f,1.f,11.f}) {
        const MistNode kernels[]={{1.6f,0,0,.25f*scale,1,1,1,0},{1,0,0,.52f*scale,1,1,1,0}};
        params.waves.mist=scale>0.f?MistField{kernels,2}:MistField{};
        const float layer=scale==1.e-6f?0.f:.11f;
        params.camera[C_FOG]=layer;
        const float alpha=-std::expm1(-liveFog::depth(o,d,end));
        int got[2][bins]={},escaped=0;
        for(int i=0;i<N;i++) {
            float g=0.f;
            const float t=liveFog::event(o,d,end,seed,g,alpha);
            if(!(t>=0.f && t<=end)) { ++escaped; continue; }
            ++got[g==mist::anisotropy][std::min(bins-1,int(t*bins/end))];
        }
        double tau=0.,expected[2]={},integral[2]={},error=0.;
        for(int i=0;i<resolution;i++) {
            const double dt=double(end)/resolution,x=(i+.5)*dt;
            auto lobe=[&](double centre) {
                const double r=x-centre,v=std::max(0.,1.-r*r);
                return v*v;
            };
            const double rho=scale*(.52*lobe(1)+.25*lobe(1.6)),delta=(rho+layer)*dt;
            const double tr=dt*std::exp(-tau-.5*delta)/alpha;
            expected[0]+=layer*tr; expected[1]+=rho*tr;
            tau+=delta;
            if((i+1)%(resolution/bins)) continue;
            for(int k=0;k<2;k++) {
                integral[k]+=double(got[k][i/(resolution/bins)])/N;
                error=std::max(error,std::abs(integral[k]-expected[k]));
            }
        }
        std::printf("      scale %.4g alpha %.8g miss %d marked CDF error %.8g\n",scale,alpha,escaped,error);
        check(escaped<=1 && error<.003 && std::abs(double(alpha)/-std::expm1(-tau)-1)<1.e-5,
              "conditioned flight in overlapping height and mist fields");
    }
    params.waves.mist={};
    params.camera[C_FOG]=0;
}

// 6. MLT film: a constant background gives 1 at the edges and corners with the Gaussian filter (review section 9).
static void filmMargin() {
    cpuOffline.filterRadius = 1.5f;
    const int W = 8, H = 6;
    params.width = W; params.height = H;
    params.camera[12] = .45f; params.camera[13] = float(W) / H;
    bidir::Camera cam; cam.init();
    std::vector<double> img(size_t(W) * H, 0.0);
    const int N = 1200;
    const float x0 = -cam.margin, x1 = W + cam.margin, y0 = -cam.margin, y1 = H + cam.margin;
    for (int j = 0; j < N; ++j) for (int i = 0; i < N; ++i) {
        const float x = x0 + (x1 - x0) * (i + .5f) / N, y = y0 + (y1 - y0) * (j + .5f) / N;
        bidir::filteredSplat(x, y, W, H, [&](int a, int b, float wgt) { img[size_t(b) * W + a] += wgt; });
    }
    const double area = (x1 - x0) * (y1 - y0) / (double(N) * N);
    const double inside = img[size_t(2) * W + 3] * area, edge = img[size_t(2) * W + 0] * area, corner = img[0] * area;
    std::printf("      expected pixel value (constant 1): interior %.4f, first column %.4f, corner %.4f; film area %.1f\n",
                inside, edge, corner, cam.filmArea());
    check(std::fabs(edge - 1) < 5e-3 && std::fabs(corner - 1) < 5e-3, "PSSMLT film with the filter margin: edge and corner pixels see the whole kernel");
}

// 7. Water waves at a world point do not depend on the floating origin (review section 11).
static void waves() {
    const float time = 37.25f;
    const double wx = 2048.0 + 3.37, wz = 2048.0 - 5.81;
    WaveField phase0{}, phase{};
    wavePhases(0.0, 0.0, time, phase0.legacy); wavePhases(2048.0, 2048.0, time, phase.legacy);
    // reference: the world position evaluated in double precision through the same formula
    auto reference = [&](double x0, double z0) {
        const double dirX[5]={.96,-.55,.32,-.89,.71}, dirZ[5]={.28,.83,-.95,-.45,.70}, wl[5]={5.3,3.1,1.9,1.17,.73}, st[5]={.030,.026,.019,.013,.008};
        const auto f = [](double v) { return double(float(v)); };
        double x = x0 + .35 * std::sin(f(.21) * z0 + f(.13) * time), z = z0 + .35 * std::sin(f(.19) * x0 - f(.11) * time);
        double dx = 0, dz = 0;
        for (int i = 0; i < 5; ++i) {
            const double k = double(2.f * PI / float(wl[i])), om = double(.55f * std::sqrt(9.8f * float(k)));
            const double s = f(st[i]) * std::cos(k * (f(dirX[i]) * x + f(dirZ[i]) * z) - om * time + double(1.7f * i));
            dx += s * f(dirX[i]); dz += s * f(dirZ[i]);
        }
        const double l = std::sqrt(dx * dx + 1 + dz * dz);
        return vec(float(-dx / l), float(1 / l), float(-dz / l));
    };
    const V ref = reference(wx, wz);
    const V local = waterNormal(vec(0.f, 1.f, 0.f), vec(float(wx - 2048.0), 0.f, float(wz - 2048.0)), time, phase);
    const V plain = waterNormal(vec(0.f, 1.f, 0.f), vec(float(wx - 2048.0), 0.f, float(wz - 2048.0)), time, phase0);
    auto angle = [](V a, V b) { return std::acos(std::min(1.f, dot3(unit(a), unit(b)))) * 180.f / PI; };
    std::printf("      origin 2048: wave normal vs world reference %.4f deg (without the phases %.3f deg)\n", angle(local, ref), angle(plain, ref));
    check(angle(local, ref) < .05f, "wave normal follows the world position across an origin move");
}

// 8. Reservoir stores estimate the full sum (review section 6).
static void reservoirs() {
    constexpr int n=40, trials=20000, capacity=bidir::LOCAL_VERTICES;
    double full=0,estimate=0;
    bidir::Vertex v[n]{};
    int retained[n]{};
    bool same=true;
    for(int i=0;i<n;++i) v[i].dVCM=float(i+1);
    for(int t=0;t<trials;++t) {
        bidir::LocalVertices<capacity> own;
        bidir::VertexIndices<capacity> indices;
        indices.storage=v;
        // A new salt in every trial. Reusing zero here would repeat one
        // subset 20,000 times, even when the positions are randomized.
        own.salt=indices.salt=hash32(unsigned(t)+99u);
        for(int i=0;i<n;++i) {
            full+=v[i].dVCM;
            own.vertex(v[i]);
            indices.index(unsigned(i));
        }
        same&=indices.count()==capacity && indices.subsampled()==n-capacity;
        for(int i=0;i<own.count();++i) {
            same&=own.at(i).dVCM==indices.at(i).dVCM;
            estimate+=indices.at(i).dVCM*indices.scale();
            ++retained[indices.ids[i]];
        }
    }
    double worst=0;
    for(int count:retained)
        worst=std::max(worst,std::abs(double(count)*n/(capacity*trials)-1));
    std::printf("      40 vertices into 16 slots: mean / full sum %.5f, worst marginal %.5f\n",estimate/full,worst);
    check(same && worst<.05 && std::fabs(estimate/full-1)<.005,
          "same weighted reservoir and uniform inclusion of each light vertex");
}

// 9. Weak absorbers (clear glass, ice, default water): RGB of the spectral transmission after d blocks against the
// RGB model exp(-sigma d), for the fitted basis, radiance fit and one-block dye fit.
static V rgbOfTransmission(const std::vector<float>& table, V sigma, float d, int method) {
    double x = 0, y = 0, z = 0;
    for (float l = 360.5f; l < 830.f; l += 1.f) {
        const Wavelengths w = single(l);
        float s;
        if (!method) s=absorption::spectrum(sigma,w).v[0];
        else if (method==1) s=unboundedSpectrum(table.data(),sigma,w).v[0];
        else s = -std::log(std::max(albedoSpectrum(table.data(), vec(std::exp(-sigma.x), std::exp(-sigma.y), std::exp(-sigma.z)), w).v[0], 1e-7f));
        const double T = std::exp(-double(s) * d);
        const V c = cieXYZ(l);
        x += T * c.x; y += T * c.y; z += T * c.z;
    }
    return xyzToRgbE(vec(float(x / CIE_Y_INTEGRAL), float(y / CIE_Y_INTEGRAL), float(z / CIE_Y_INTEGRAL)));
}
static void weakAbsorbers(const std::vector<float>& table) {
    const char* names[3] = {"glass", "ice", "water (default tint)"};
    const V sig[3] = {vec(.008f, .003f, .005f), vec(.060f, .025f, .010f), vec(.30f, .085f, .045f)};
    double worst[3]{};
    for (int m = 0; m < 3; ++m) for (float d : {1.f, 4.f, 16.f}) {
        const V target = vec(std::exp(-sig[m].x * d), std::exp(-sig[m].y * d), std::exp(-sig[m].z * d));
        double err[3];
        for (int k=0;k<3;++k) {
            // Deep cyan can be outside the RGB gamut. log(T.r) then returned NaN
            // and std::max silently dropped the 16-block water case.
            const V delta = rgbOfTransmission(table, sig[m], d, k) - target;
            if (!std::isfinite(delta.x) || !std::isfinite(delta.y) || !std::isfinite(delta.z)) {
                check(false, "non-finite spectral transmission");
                return;
            }
            err[k] = std::max({std::fabs(delta.x), std::fabs(delta.y), std::fabs(delta.z)});
            worst[k] = std::max(worst[k], err[k]);
        }
        std::printf("      %-21s d=%4.0f: max RGB transmission error: basis %.6f, sigma %.6f, dye %.6f\n",
                    names[m], d, err[0], err[1], err[2]);
    }
    std::printf("      worst: basis %.6f, sigma %.6f, dye %.6f\n",worst[0],worst[1],worst[2]);
    check(worst[0]<.028 && worst[0]<.4*std::min(worst[1],worst[2]),
          "weak absorbers: optical basis improves both RGB fits at worst depth");
}

// At noon a tread and its riser can be inside the same query sphere. The riser must
// not collect the tread's photons, even with the wide first-hit footprint.
static void stepCaustic() {
    const V wall=vec(1,0,0), floor=vec(0,1,0);
    const float r2=.1f*.1f;
    check(!bidir::onMergeDisk(vec(.004f,.005f,0),r2,wall,floor), "no floor-to-wall photon leak");
    check(!bidir::onMergeDisk(vec(.01f,0,0),r2,wall,-wall), "no leak across parallel sheets");
    check(bidir::onMergeDisk(vec(.0001f,0,.08f),r2,wall,-wall), "coplanar transmission across a quad seam");
    check(!bidir::onMergeDisk(vec(0,0,.11f),r2,wall,wall), "finite kernel support");
}

// Simulate a scheduler selecting BPT only after a particular quarter of the
// spectrum was measured. A uniform marginal alone does not pass this check.
static void packetSelection() {
    OfflineParams p{};
    p.integrator=7; p.bidirMode=3; p.seed=4789;
    double sum[4]={}; int n[4]={};
    float last=bidir::packetSample(p,317);
    for (p.iteration=1;p.iteration<=262144;++p.iteration) {
        const float u=bidir::packetSample(p,317);
        if (!(last>=0.f && last<1.f && u>=0.f && u<1.f)) { check(false,"valid packet coordinates"); return; }
        const int bucket=int(4*last);
        sum[bucket]+=u; ++n[bucket]; last=u;
    }
    bool ok=true;
    for (int i=0;i<4;++i) ok=ok && n[i]>60000 && std::abs(sum[i]/n[i]-.5)<.01;
    check(ok,"Adaptive BPT packet mean after selection on the previous packet");

    // The whole BPT pass used to see a single hero wavelength even when
    // no vertices could be merged. Inspect the colour spread across pairs.
    V white{};
    constexpr unsigned pairs=65536;
    for(unsigned i=0;i<pairs;++i) {
        const float u=bidir::packetSample(p,i);
        auto w=balancedPacket(u);
        terminateSecondary(w);
        white=white+spectrumToRgb(sp(1.f),w);
        if(bidir::packetSample(p,(i+3*pairs)%pairs)!=u) {
            check(false,"matching packet for a reused light path");
            return;
        }
    }
    const V err=white*(1.f/pairs)-gray(1.f);
    check(dot3(err,err)<.001f,"Adaptive BPT has colour diversity within one pass");
    p.sharedPacket=.317f;
    for(int mode:{1,2,4}) {
        p.bidirMode=mode;
        check(bidir::packetSample(p,0)==p.sharedPacket && bidir::packetSample(p,179)==p.sharedPacket,
              "merging keeps the shared packet");
    }
}

// Two contiguous tiles, with different dielectric finishes. Inspect the
// actual nonlocal walk, including the direction used for light subpaths.
static void spatialTransfer() {
    const int savedDispersion=cpuOffline.waterDispersion;
    cpuOffline.waterDispersion=1;
    Quad tiles[2]{};
    const Quad* section=tiles;
    unsigned colors[2]{},spec[]={0xffff1aa4u,0xffff0a63u};
    diffusion::Graph graph;
    for(int i=0;i<2;i++) {
        auto& q=tiles[i];
        for(int k=0;k<4;k++)
            q.v[k]={float(i+(k>1))-1.f,0,k==0||k==3?-.5f:.5f,.25f+i*.5f,.5f,~0u};
        // Masked, equal scales for every wavelength, unit strength.
        q.material=9u|(3u<<8)|(42u<<10)|(42u<<16)|(42u<<22)|(15u<<28);
        diffusion::Face face{};
        if(!diffusion::describe(q,i,face)) {check(false,"boundary test geometry");return;}
        graph.faces.push_back(face);
    }
    graph.build();
    params=Params{}; params.offline=&cpuOffline;
    params.sections=&section; params.diffusion=graph.view();
    params.atlas=reinterpret_cast<unsigned char*>(colors);
    params.atlasWidth=2; params.atlasHeight=1; params.specAtlas=spec;
    params.camera[C_FEATURES]=float(ROUGH_DIFFUSE);
    Wavelengths w=single(400);
    for(int i=0;i<NW;i++) w.l[i]+=i*100;
    const V v=unit(vec(.89f,.45f,0)), origin=vec(-.001f,0,.12f);
    constexpr int n=32768;
    bool valid=graph.links==1;
    double error=0,glint=0;
    for(bool dark:{true,false}) for(unsigned host:{0u,3u}) for(bool masked:{true,false}) {
        colors[0]=colors[1]=dark?0xff000000u:0xffd4d4d4u;
        spec[1]=masked?0xff000a63u:0xffff0a63u;
        const V l=dark?vec(-v.x,v.y,0.f):unit(vec(.11f,.92f,.27f));
        const auto s=diffusion::at(graph.faces[0],origin);
        Scatter input{};
        input.bsdf=makeBsdfRaw(s,v,host); input.wo=v;
        diffusion::prepare(input,s);
        if(!input.diffusionFace || !input.bsdf.granular) {check(false,"boundary chart");break;}
        const SP baseline=bidir::evalDirS(input,v,l,w).value;
        unsigned crossing=0,travel=0;
        for(unsigned i=1;i<=n;i++) {
            auto sc=input;
            V p=origin;
            SP beta=sp(1.f);
            scatterSpatial(sc,p,beta,w,hash32(i));
            const auto ev=bidir::evalDirS(sc,sc.wo,l,w);
            const auto adj=bidir::importanceS(sc,l,w);
            const bool moved=dot3(p-origin,p-origin)>0;
            crossing+=p.x>0; travel+=moved;
            for(int j=0;j<NW;j++) {
                const double score=beta.v[j]*ev.value.v[j],reverse=beta.v[j]*adj.v[j];
                valid&=std::isfinite(score) && std::isfinite(reverse) && score>=0 && ev.pdf>0;
                error=std::max(error,std::abs(score-reverse)/std::max(1.e-7,score+reverse));
                if(dark && sc.bsdf.lambertOnly) valid&=score<1.e-6;
                if(dark && !sc.bsdf.lambertOnly)
                    glint=std::max(glint,std::abs(.25*score/baseline.v[j]-1.));
            }
        }
        valid&=masked?(crossing==0 && travel>n/4):(crossing>n/4 && std::abs(double(travel)/n-.75)<.02);
    }
    std::printf("spatial specular relative %.8g, radiance / importance %.8g\n",glint,error);
    check(valid && error<1.e-5 && glint<.0001,"rough chart seam, blocked texel and dispersed water");
    params=Params{}; params.offline=&cpuOffline;
    cpuOffline.waterDispersion=savedDispersion;
}

// On a dispersive camera chain, compare each direction separately against
// a packet arriving from that direction. A masked lane must stay dark.
static void reconnectedMaterials() {
    Wavelengths w{};
    for (int i=0;i<NW;i++) { w.l[i]=407.f+89.f*i; w.pdf[i]=1.f; }
    double worst=0,plain=0,pdf=0;
    unsigned compared=0,masked=0;
    bool masks=true;
    auto checkMasks=[&](const Scatter& v,const LaneWo& lanes,V wi,const SpecEval& result,float expected) {
        // The mask cannot change which BSDF the walk sampled. Photon
        // merging needs just the selected values and never consumes a PDF.
        for(unsigned mask=0;mask<(1u<<NW);++mask) {
            const auto chosen=evalLanes(v,lanes,wi,w,mask);
            const auto photon=photonLaneValues(v,lanes,wi,w,mask);
            masks=masks && std::isfinite(chosen.pdf);
            pdf=std::max(pdf,fabs(double(chosen.pdf)-expected));
            for(int i=0;i<NW;++i) {
                const float target=mask&(1u<<i)?result.value.v[i]:0.f;
                masks=masks && chosen.value.v[i]==target && photon.v[i]==target;
                ++masked;
            }
        }
    };
    auto direction=[](float mu,float phi) {
        float sinTheta=sqrtf(sat(1.f-mu*mu));
        return vec(cosf(phi)*sinTheta,sinf(phi)*sinTheta,mu);
    };
    for (bool granular:{false,true}) for (float pile:{0.f,.35f,1.f}) for (int wet:{0,87,255}) {
        Scatter v{};
        auto& m=v.bsdf;
        m.ns=m.ng=vec(0,0,1);
        m.alpha=.42f;
        m.layer.share=-pile;
        m.diffuse=vec(.62f,.13f,.06f);
        m.f0=gray(.04f);
        m.granular=granular;
        m.coat=wet;
        LaneWo lanes{};
        lanes.nsRaw=m.ns;
        lanes.f=fresnelSpectrum(m,w);
        lanes.d=diffuseSpectrum(m,w);
        for(int i=0;i<NW;i++) lanes.wo[i]=direction(.07f+.27f*i,.4f*i);
        v.wo=lanes.wo[0];
        m.pSpec=specularProbability(m,lanes.wo[0].z);
        for(float mu:{-.83f,-.01f,.01f,.15f,.52f,.82f,1.f}) for(int k=0;k<24;k++) {
            V wi=direction(mu,k*(PI/12.f));
            const auto result=evalLanes(v,lanes,wi,w);
            float expected=0.f;
            for(int i=0;i<NW;i++) {
                auto parts=evalBsdfParts(m,lanes.wo[i],wi);
                const auto packet=bsdfSpectrum(m,parts,w);
                float a=result.value.v[i],b=packet.v[i];
                double error=fabs(double(a)-b)/(1.e-6+std::max(a,b));
                if(!std::isfinite(error)) error=1.;
                double& maximum=pile>0.f?worst:plain;
                maximum=std::max(maximum,error);
                expected+=parts.pdf*(1.f/NW);
                ++compared;
            }
            checkMasks(v,lanes,wi,result,expected);
            if(!granular && !wet && pile==0.f) {
                Scatter fog=v;
                fog.medium=true; fog.g=.65f;
                // Phase sampling keeps the original proposal and has
                // support for every lane. It has no BSDF mixture.
                checkMasks(fog,lanes,wi,evalLanes(fog,lanes,wi,w),phasePdf(fog,-v.wo,wi));
            }
        }
    }
    std::printf("      %u lanes, bare %.8g pile %.8g mixture PDF %.8g, %u masked values\n",compared,plain,worst,pdf,masked);
    check(plain<.0001 && worst<.0001 && pdf<1.e-7 && masks,"reconnected material, masks and proposal");
}

// Test the camera and light side crossings independently of the layer's
// implementation. Use the vector Snell solver and dry packet as references.
static void waterFilm() {
    Wavelengths w{};
    for(int i=0;i<NW;i++) { w.l[i]=392.f+112.f*i; w.pdf[i]=1.f; }
    auto direction=[](float mu,float phi) {
        const float s=sqrtf(sat(1.f-mu*mu));
        return vec(s*cosf(phi),s*sinf(phi),mu);
    };
    const V n=vec(0,0,1);
    auto fresnel=[&](float c,float eta) {
        return solveInterface(-direction(sat(c),0),n,1.f,eta).fresnel;
    };
    const auto saved=cpuOffline.waterDispersion;
    double worst=0,rgb=0,peak=0;
    unsigned total=0;
    for(bool disperse:{false,true}) for(float pile:{0.f,.7f}) for(int coverage:{17,133,255}) {
        cpuOffline.waterDispersion=disperse;
        Bsdf m{};
        m.ns=m.ng=n;
        m.alpha=.43f;
        m.layer.share=-pile;
        m.diffuse=vec(.62f,.19f,.07f);
        m.f0=gray(.042f);
        m.granular=true;
        for(float nv:{.013f,.14f,.38f,.69f,1.f}) for(float nl:{.016f,.12f,.48f,.7f,1.f}) for(int k=0;k<16;k++) {
            const V wo=direction(nv,0),wi=direction(nl,k*PI/8.f);
            m.coat=0;
            m.pSpec=specularProbability(m,nv);
            const SP dry=bsdfSpectrum(m,evalBsdfParts(m,wo,wi),w);
            const V flat=evalBsdf(m,wo,wi).value;
            m.coat=coverage;
            m.pSpec=specularProbability(m,nv);
            const auto wet=bsdfSpectrum(m,evalBsdfParts(m,wo,wi),w);
            const auto color=evalBsdf(m,wo,wi);
            V h=unit(wo+wi);
            const float a=filmAlpha(m),a2=a*a,theta=sat(dot3(wo,h));
            const float g=ggxHalfD(n,h,sat(h.z),a2)*smithVis(nl,nv,a2)*nl;
            auto reference=[&](float base,float eta) {
                const float t=(1.f-fresnel(nv,eta))*(1.f-fresnel(nl,eta));
                return base+coverage*(1.f/255.f)*((t-1.f)*base+g*fresnel(theta,eta));
            };
            auto diff=[](float a,float b) {return std::abs(double(a)-b)/(1.e-5+std::max(a,b));};
            rgb=std::max(rgb,diff(color.value.x,reference(flat.x,indexOf(3u,1))));
            for(int i=0;i<NW;i++) {
                float eta=disperse?waterIndex(w.l[i]):indexOf(3u,1);
                worst=std::max(worst,diff(wet.v[i],reference(dry.v[i],eta)));
                peak=std::max(peak,std::abs(double(fresnel(nv,eta))-fresnel(nv,indexOf(3u,1))));
                ++total;
            }
        }
    }
    cpuOffline.waterDispersion=saved;
    std::printf("      %u film values, RGB %.8g spectrum %.8g index change %.8g\n",total,rgb,worst,peak);
    check(worst<.0002 && rgb<.0002 && peak>.001,"thin water Fresnel and coated pile against Snell");
}

// In a reciprocal MIS weight, two independently intersected paths
// evaluate the directional proposal at the same vertex. Test coordinates
// of voxel faces, slabs, stairs and panels, including negative positions.
static void guideCoordinates() {
    unsigned seed=381047;
    int pairs=0,mismatched=0;
    for(int i=0;i<65536;++i) {
        const float span=exp2f(float(2+i%10));
        const float plane=roundf((random01(seed)-.5f)*span*16.f)*(1.f/16.f);
        const float a=(random01(seed)-.5f)*span;
        const float b=(random01(seed)-.5f)*span;
        auto key=[&](float h,float& size) {
            V p=i%3==0?vec(h,a,b):i%3==1?vec(a,h,b):vec(a,b,h);
            return guideKey(p,size);
        };
        // Round to opposite sides of the true coordinate. A path at an
        // actual scale transition may legitimately change grid level.
        const float err=3.e-7f*span;
        float A,B;
        unsigned ka=key(plane-err,A),kb=key(plane+err,B);
        if(A!=B) continue;
        ++pairs;
        if(ka!=kb) ++mismatched;
    }
    std::printf("      voxel guide cells %d mismatches in %d pairs\n",mismatched,pairs);
    check(pairs>65000 && !mismatched,"voxel faces share a guide cell after reciprocal intersection");
}

// A key light, any nonempty delta chain and a first water scatter.
// Change the MIS partition, never any sampling probability. The two
// walks only know density ratios relative to their own strategy.
static void solarPartition() {
    const auto restore=cpuOffline;
    cpuOffline.integrator=7; cpuOffline.bidirMode=3;
    cpuOffline.waterGuide=11; cpuOffline.adaptiveSunShare=1.f;
    KeyLight key{};
    key.dir=vec(0.f,1.f,0.f);
    const auto normal=key.dir;
    const float surface=bidir::waterSunScore(key,normal,false);
    const float medium=bidir::waterSunScore(key,normal,true);
    check(surface>1000.f && medium>surface && medium<=32768.f,"underwater camera strategy gets support for a solar caustic");
    cpuOffline.bidirMode=1;
    check(!bidir::waterSunScore(key,normal,false),"no camera reweighting with Adaptive photon merging");
    cpuOffline.bidirMode=3; cpuOffline.adaptiveSunShare=0.f;
    check(!bidir::waterSunScore(key,normal,false),"explicit Adaptive camera score control");
    cpuOffline.adaptiveSunShare=1.f; cpuOffline.waterGuide=2;
    check(!bidir::waterSunScore(key,normal,true),"only an enabled beam can change weights");
    cpuOffline.waterGuide=11;
    check(!bidir::waterSunScore(key,-normal,true),"beam has no support in the opposite hemisphere");

    unsigned seed=749342u;
    double err=0.,maxIndividual=0.;
    auto density=[&]() {return expf(18.f*(random01(seed)-.5f));};
    for(int i=0;i<65536;++i) {
        key.dir=unit(vec(random01(seed)-.5f,.03f+.95f*random01(seed),random01(seed)-.5f));
        const V axis=-solveInterface(-key.dir,normal,1.f,1.335f).refracted;
        const V wi=sampleSolarLobe(axis,.04f,seed);
        const float f=bidir::waterSunScore(key,wi,(i&1)!=0);
        bidir::State camera{};
        camera.sunScore=f;
        const int n=2+(i%11);
        float q[12];
        double sum=0.;
        for(int k=0;k<n;++k) {q[k]=density();sum+=q[k]*(k?1.:1.+f);}
        float alternatives=0.f;
        for(int k=1;k<n;++k) alternatives+=q[k]/q[0];
        const double w0=1.f/(1.f+alternatives*bidir::cameraCompetitorScale(camera));
        double weight=w0;
        maxIndividual=std::max(maxIndividual,std::fabs(w0-q[0]*(1.+f)/sum));
        for(int k=1;k<n;++k) {
            bidir::State light{};
            light.dVC=q[0]/q[k];
            bidir::promoteCamera(light,f);
            float rest=0.f;
            for(int j=1;j<n;++j) if(j!=k) rest+=q[j]/q[k];
            const double wk=1.f/(1.f+rest+light.dVC);
            maxIndividual=std::max(maxIndividual,std::fabs(wk-q[k]/sum));
            weight+=wk;
        }
        err=std::max(err,std::abs(weight-1.));
        camera.dVCM=density();
        if(bidir::cameraCompetitorScale(camera)!=1.f) err=1.;
    }
    std::printf("solar MIS partition %.8g, per strategy %.8g\n",err,maxIndividual);
    check(err<1.e-6 && maxIndividual<1.e-6,"solar MIS partition with mixed strategy densities and delta support");
    double discError=0.;
    for(float p: {0.f,.001f,.02f,.3f,.6f,.89f,.999f,1.f}) {
        for(float floor: {0.f,.25f,.5f,.75f,.9375f}) {
            const float a=p==0.f?0.f:std::max(p,floor);
            SP refl{},trans{};
            for(int i=0;i<NW;++i) refl.v[i]=trans.v[i]=float(i+1);
            if(bidir::discCoin(refl,0.f,p,floor)!=(a>0.f)) discError=1.;
            if(bidir::discCoin(trans,std::min(.99999994f,a),p,floor)!=(a==1.f)) discError=1.;
            for(int i=0;i<NW;++i) {
                // Independent branch contributions. A unit furnace alone
                // cannot detect a transfer between reflection and refraction.
                discError=std::max(discError,std::fabs(double(a)*refl.v[i]/(i+1)-p));
                discError=std::max(discError,std::fabs((1.-a)*trans.v[i]/(i+1)-(1.-p)));
            }
        }
    }
    check(discError<2.e-7,"disc reflection and transmission keep their separate packet integrals");
    bidir::DiscReturn reflection{};
    bidir::State ray{};
    bidir::Rng rng{78u};
    const Wavelengths source=balancedPacket(.21875f);
    ray.w=source;
    terminateSecondary(ray.w);
    ray.media={3u,2u};
    ray.fresh=2;
    ray.band=4;
    ray.dVC=ray.dVCM=ray.dVM=ray.sunScore=5.f;
    ray.carry=42.f;
    reflection={vec(.25f,2.f,0.f),vec(0.f,1.f,0.f),sp(.02f),926u,true};
    bool clean=reflection.pop(ray,source,rng) && !reflection.pop(ray,source,rng);
    clean=clean && ray.media.current==0 && ray.media.outer==0 && !ray.light && ray.look && ray.specular &&
          ray.finite && ray.len==2 && ray.fresh==0 && ray.band==0 && ray.carry==0.f && ray.dVC==0.f &&
          ray.dVCM==0.f && ray.dVM==0.f && ray.sunScore==0.f && ray.o.x==.25f && ray.d.y==1.f && rng.s==926u;
    for(int i=0;i<NW;++i) clean=clean && ray.w.pdf[i]==source.pdf[i] && ray.w.l[i]==source.l[i] && ray.beta.v[i]==.02f;
    check(clean,"disc reflection restores a whole primary packet independently of transmission");
    cpuOffline=restore;
}

int main() {
    const auto& table=rgbCoefficients();
    cpuOffline = OfflineParams{}; cpuOffline.rgbTable = table.data(); cpuOffline.filterRadius = .5f;
    params = Params{}; params.offline = &cpuOffline; params.width = 64; params.height = 64;
    cpuOffline.sceneRadius = 10.f;
    waterFilm();
    reconnectedMaterials();
    passivity(table);
    normals();
    waterAdjoint();
    sunDisc();
    guideCoordinates();
    solarPartition();
    fogCompetition();
    sprayCompetition();
    conditionedFlight();
    filmMargin();
    waves();
    reservoirs();
    weakAbsorbers(table);
    stepCaustic();
    packetSelection();
    spatialTransfer();
    std::printf(failures ? "FAILED: %d check(s)\n" : "ALL PASS\n", failures);
    return failures ? 1 : 0;
}
