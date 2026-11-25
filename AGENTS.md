# SpectralGI workspace notes

Source: `outputs/SpectralGI` (native/ = OptiX device + JNI host, src/ = Fabric 1.21.1 mod, tools/ = build + tests).
Game instance: `outputs/Spectral-1.21.1` (Launch.ps1). Backup of pre-lighting-rework source: `work/backup-before-lighting`.
No git on this machine. Python is not on PATH; use
`C:\Users\ROG\.cache\codex-runtimes\codex-primary-runtime\dependencies\python\python.exe`.
JDK: `C:\Program Files\Java\jdk-25.0.5.0.3`. Scripts need `powershell -NoProfile -ExecutionPolicy Bypass`.

## Build (from outputs/SpectralGI)
1. PTX: `python tools/build-device.py --sdk ../../work/sdk`
2. DLL: `powershell -NoProfile -ExecutionPolicy Bypass -File tools/build-native.ps1 -Jdk 'C:\Program Files\Java\jdk-25.0.5.0.3'`
3. Jar + deploy: `python tools/build-java.py --cache ../../work/java --jdk 'C:\Program Files\Java\jdk-25.0.5.0.3' --deploy`
   (a javac deprecation note on stderr is expected)

4. DLSS bridge (only after editing native/ngxbridge.cpp): `powershell -NoProfile -ExecutionPolicy Bypass -File tools/build-ngxbridge.ps1`
   Uses the portable MSVC in `work/msvc` (setup_x64.bat) and NVIDIA's `work/sdk/dlss/lib/nvsdk_ngx_s.lib`; copies
   `ngxbridge.dll` and `nvngx_dlssd.dll` into src/main/resources/native/windows-x86_64 (packed into the jar).
   build-device.py also compiles native/nrc.cu (neural radiance cache training kernels) to nrc.ptx.

## Verify
- GPU regression suite (must print PASS): `java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-1.0.0.jar tools/OpticsCheck.java`
- In-game QA suite (from outputs/Spectral-1.21.1):
  `powershell -NoProfile -ExecutionPolicy Bypass -Command "& .\Launch.ps1 -Suite -Frames 240 -CaptureDir '<dir>' -JvmOption @('-Dspectralgi.qaWorldTime=3400')"`
  Single view: `-Qa -JvmOption @('-Dspectralgi.qaView=water','-Dspectralgi.qaPan=40', ...)` (pass JVM options via -Command, not -File).
- Always pass `-Dspectralgi.qaWorldTime=3400` (the save's original time); other values are saved into the world.
- summary.txt reports optix_p50_ms, internal_width_range, exposure and mean history length.

- Real display size: add `-Width 2560 -Height 1600` to Launch.ps1 (the user's screen). DLSS is the default denoiser.
- `-Dspectralgi.qaSettings=true` opens the F7 settings screen after 150 frames (pauses the game; QA then waits).

## DLSS Ray Reconstruction / settings
- MinGW cannot link NVIDIA's NGX loader, so native/ngxbridge.cpp (MSVC) exposes a C API loaded at run time.
- NGX CUDA resources: CUtexObject over CUDA arrays for inputs; the OUTPUT must be a CUsurfObject (else 0xbad00009).
- RR accepts no render size below a mode's optimum (Ultra Performance has no range at all), so frame-time
  control switches modes (SpectralClient.autoMode: quality/balanced/performance/ultra performance).
- Alpha (vanilla blend) goes through DLSS (AlphaUpscaling flag); a separately upsampled alpha caused sky ghosts.
- Guides: deterministic first surface; through clear glass/water the surface behind it (primary surface replacement).
- Any NGX failure disables DLSS at run time and falls back to the OptiX denoiser (NativeBridge.dlssActive()).
- Settings: F7 screen, saved to <game>/config/spectralgi.properties; -Dspectralgi.* overrides the file.
- Neural radiance cache (flag 128, experimental, off by default): ends paths at the 2nd vertex AFTER that vertex's
  NEE (direct light stays exact; without this, sharp sun/shadow light was blurred away: -25..-40% on a shaded floor).
  Cache = hash grid + MLP predicting outgoing indirect radiance / reflectance (factorized). Inference is a batched
  CUDA pass (nrcInfer, one query per pixel, shared-memory weights), not inside the OptiX megakernel. Training
  kernel exits early for blocks past the record count (idle blocks used to run the full loops: +1.5 ms).
  Measured at 12 bounces, 2560x1600: neutral to -8% frame time.
- SPECTRALGI_PROFILE=1 prints per-stage GPU times every 120 frames (syncs every frame; measurement only).
  At 853x533 -> 2560x1600: camera ~6 ms (closed studio), DLSS-RR eval 1.5-2.3 ms, display ~1.1 ms.
- GPU is ~98-99% busy at ~2.8 GHz in play and wall time ~= our GPU time: frames are GPU-bound, so FPS only
  improves by doing less/cheaper work (there is no idle time to fill).
- Water seen from above: DLSS guides describe the water surface, NOT the floor behind it (refraction through moving
  waves changes every frame in ways motion vectors cannot describe; PSR guides there gave ~5x more grain).
- Sun glitter on camera-visible water is a glossy GGX (alpha .05) NEE term with shadow-ray roulette; the reflected
  walk then skips the sun disc (real time only).
- Prism glass: one random band per frame (weight 3) instead of three refracted walks.
- Emitter NEE: RIS over 4 light candidates at the primary vertex (1 deeper); MIS uses the candidate pdf on both sides.
- DLSS auto mode steps up only if the predicted cost (pixels ~ 1/upscale^2) fits 85% of the budget (no oscillation).
- Exposure is metered on the DLSS output (metering the noisy input made exposure depend on the noise level).
- Shadow rays to area lights connect offset receiver -> sampled point lifted off the lamp (no fixed gap); finite
  connections keep their endpoint across interface crossings. Environment radiance is always evaluated directly
  (the baked table only provides the sampling pdf).

## Review 2026-11-24 fixes (see work/review-1124-plan.md)
- DLSS jitter passed to NGX = (0.5 - j): rays start at pixel + j (static-image instability 11.5 -> 0.70).
- Floating origin: CameraFrame sends camera positions relative to a 1024-aligned origin (NativeBridge.origin);
  host subtracts it in instance transforms and emitter table. Tests near the origin call origin(0,0).
- Emitters are sampled as their two real triangles (Emitter 128 B: diag, uv2).
- Reference mode: no deterministic first-interface split; one band for the whole path (only with DISPERSION).
- NRC: records and queries only at the second vertex when the path continues; ready after >=200k records; reset with
  the world/origin; scalar atomics + compute_75 PTX (RTX 20/30/40 can load it).
- DLSS mode skips the classic resolve buffers and the Resolve launch; DLSS failure -> that frame shows vanilla.

## Review 2026-11-25 fixes (review.md)
- Composite is depth-tested (LEQUAL, no depth writes) against vanilla's depth: the PBO holds RGBA8 followed by a
  float plane of first-hit view depth (3x3 min, 1e4 = sky); Presenter uploads it as R32F and converts with the
  projection's m22/m32. -Dspectralgi.compositeDepth=false = plain alpha composite.
  QA: -Dspectralgi.qaHoldNear=N never uploads sections within N-1 of the camera (simulates pending uploads).
- At the bounce cap a terminal BSDF segment collects emitters/sky/sun (no NEE there); light samples always use
  MIS. GI off therefore traces one extra ray per pixel. "bounces=N" = N scattering vertices for NEE and BSDF alike.
- Under water the sun through the flat surface belongs to light sampling (keyLightIn) only (walk exitState).
- Shadow rays: unbounded rays end in the open haze layer (openDepth) on a miss; weak/long chains end by
  compensated roulette (no 1e-4 cut-off, up to 64 crossings). They take the path seed.
- SUN_ONLY (analytic tests): escaping rays carry no sky.
- readLinear throws after a DLSS frame (no linear image); classic buffers are released while DLSS runs.
- Exposure readback: two pinned slots with events (never read/overwritten in flight). NRC readiness = 32 Adam steps
  (host) and >= 200k validated records counted by nrcTrain on the GPU (Params.nrcValid).
- Identical section uploads return before any transfer/GAS build. NativeBridge.lightCount() = emitters in the table.
- DLSS jitter phases = max(8, 8 x upscale^2). Auto mode / adaptive width: budget without slack.
  QA summary adds wall_p99_ms, optix_p99_ms, over_16.7ms_pct.

## Pitfalls
- Reference mode (flag 32) ignores the bounce cap: compare against real-time runs when testing truncation.
- Per-pixel ratios are meaningless for noisy estimators; OpticsCheck compares ROI totals.
- OpticsCheck: variable names in main() must be unique (javac source-launch mode rejects redeclaration).
- Keep a single optixTrace call site per loop (walk, shadowRay): extra call sites cost 7-27% in measurements.
- Free flight in a medium samples scattering collisions only (absorption analytic); sampling the full extinction made everything seen through water noisy.
- DLSS guides through water and glass describe the surface seen behind them (or the mirror image above 50% Fresnel); a "rough mirror" guide for the water surface blurs the refracted view.
- First hit on a parallel glass slab is resolved in closed form (no coin flip at the exit face); the under-water camera splits the surface deterministically plus one scatter-only start.
