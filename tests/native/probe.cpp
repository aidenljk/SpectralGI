// Numeric probes for the review-3 fixes, on the CPU build of the shared device code (the same headers the DLL's CPU
// workers compile). MinGW: g++ -std=c++17 -O2 -DNOMINMAX -D_WIN32_WINNT=0x0A00 -static probe.cpp -o probe.exe
#include "../../native/offline.cpp"
#include <cstdio>
#include <cstdlib>

using namespace offline;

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
    m.diffuse = vec(.9f, 0.f, 0.f); m.f0 = gray(.04f); m.alpha = .25f; m.translucency = 0.f;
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
        Scatter cam{}; cam.medium = false; cam.wo = toCamera[k]; cam.bsdf = makeBsdfRaw(s, toCamera[k]);
        Scatter light{}; light.medium = false; light.wo = unit(toLight[k]); light.bsdf = makeBsdfRaw(s, unit(toLight[k]));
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
    hi.side = InterfaceSide{Ns, true, true, true, true};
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

// 6. MLT film: a constant background gives 1 at the edges and corners with the Gaussian filter (review section 9).
static void filmMargin() {
    cpuOffline.filterRadius = 1.5f;
    const int W = 8, H = 6;
    params.width = W; params.height = H;
    bidir::Camera cam; cam.W = W; cam.H = H; cam.margin = bidir::filmMargin();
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
    float phase0[WAVE_PHASES], phase[WAVE_PHASES];
    wavePhases(0.0, 0.0, time, phase0); wavePhases(2048.0, 2048.0, time, phase);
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
    double full = 0, estimate = 0; const int trials = 20000;
    for (int t = 0; t < trials; ++t) {
        bidir::LocalVertices<bidir::LOCAL_VERTICES> own;
        unsigned s = hash32(unsigned(t) + 99u);
        const int n = 40;
        for (int i = 0; i < n; ++i) {
            bidir::Vertex v{}; v.p = vec(random01(s) * 10.f, random01(s) * 10.f, random01(s) * 10.f); v.dVCM = float(i + 1);
            full += v.dVCM; own.vertex(v);
        }
        double kept = 0; for (int i = 0; i < own.count(); ++i) kept += own.at(i).dVCM;
        estimate += kept * own.scale();
    }
    std::printf("      40 vertices into 16 slots: mean weighted sum / full sum %.4f\n", estimate / full);
    check(std::fabs(estimate / full - 1) < .01, "reservoir of light vertices is unbiased");
}

// 9. Weak absorbers (clear glass, ice, default water): RGB of the spectral transmission after d blocks against the
// RGB model exp(-sigma d), for the two upsampling methods (sigma itself vs the per-block transmission).
static V rgbOfTransmission(const std::vector<float>& table, V sigma, float d, bool viaSigma) {
    double x = 0, y = 0, z = 0;
    for (float l = 360.5f; l < 830.f; l += 1.f) {
        const Wavelengths w = single(l);
        float s;
        if (viaSigma) s = unboundedSpectrum(table.data(), sigma, w).v[0];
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
    double worst[2] = {0, 0};
    for (int m = 0; m < 3; ++m) for (float d : {1.f, 4.f, 16.f}) {
        const V target = vec(std::exp(-sig[m].x * d), std::exp(-sig[m].y * d), std::exp(-sig[m].z * d));
        double err[2];
        for (int k = 0; k < 2; ++k) {
            // Deep cyan can be outside the RGB gamut. log(T.r) then returned NaN
            // and std::max silently dropped the 16-block water case.
            const V delta = rgbOfTransmission(table, sig[m], d, k == 0) - target;
            if (!std::isfinite(delta.x) || !std::isfinite(delta.y) || !std::isfinite(delta.z)) {
                check(false, "non-finite spectral transmission");
                return;
            }
            err[k] = std::max({std::fabs(delta.x), std::fabs(delta.y), std::fabs(delta.z)});
            worst[k] = std::max(worst[k], err[k]);
        }
        std::printf("      %-21s d=%4.0f: max RGB transmission error: upsampled sigma %.3f, upsampled transmission %.3f\n", names[m], d, err[0], err[1]);
    }
    std::printf("      worst: upsampled sigma %.3f, upsampled transmission %.3f\n", worst[0], worst[1]);
    check(worst[0] <= worst[1], "weak absorbers: upsampling sigma itself matches the RGB model at least as well");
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
    float last=bidir::packetSample(p);
    for (p.iteration=1;p.iteration<=262144;++p.iteration) {
        const float u=bidir::packetSample(p);
        if (!(last>=0.f && last<1.f && u>=0.f && u<1.f)) { check(false,"valid packet coordinates"); return; }
        const int bucket=int(4*last);
        sum[bucket]+=u; ++n[bucket]; last=u;
    }
    bool ok=true;
    for (int i=0;i<4;++i) ok=ok && n[i]>60000 && std::abs(sum[i]/n[i]-.5)<.01;
    check(ok,"Adaptive BPT packet mean after selection on the previous packet");
}

int main() {
    std::vector<float> table; fitRgbTable(table);
    cpuOffline = OfflineParams{}; cpuOffline.rgbTable = table.data(); cpuOffline.filterRadius = .5f;
    params = Params{}; params.offline = &cpuOffline; params.width = 64; params.height = 64;
    cpuOffline.sceneRadius = 10.f;
    passivity(table);
    normals();
    waterAdjoint();
    sunDisc();
    fogCompetition();
    filmMargin();
    waves();
    reservoirs();
    weakAbsorbers(table);
    stepCaustic();
    packetSelection();
    std::printf(failures ? "FAILED: %d check(s)\n" : "ALL PASS\n", failures);
    return failures ? 1 : 0;
}
