# SpectralGI workspace notes

Source: `outputs/SpectralGI` (native/ = OptiX device + JNI host, src/ = Fabric 1.21.1 mod, tools/ = build + tests).
Game instance: `outputs/Spectral-1.21.1` (Launch.ps1). Backup of pre-lighting-rework source: `work/backup-before-lighting`.
Backup before the review-3 fixes (2026-11-26): `work/backup-before-review3` (native, java, tools, assets).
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
- Two different transmissive blocks side by side (stained glass of two colours, glass against ice) are drawn as two coplanar quads. Contacts.java marks them at upload (other medium in the four vertex alpha bytes) and boundary() treats them as ONE interface; unmarked, such windows render black or far too bright. Vanilla insets water faces by 0.001, so water is never marked.
- Lamp connections through one parallel glass/ice slab follow the refracted path (slabTangent/slabSpread in optics.cuh, lamp job in walk()); both MIS sides use the lamp's area density over the solid angle of that path. Finite shadow rays step along the ray (stepAlong): stepping along the normal made them hit the lamp itself beyond 45 degrees.
- Values kept alive across optixTrace are expensive, not only call sites: a shadowRay that re-traced the refracted path in stages cost 15-30% in every view; the current form costs about 5%. `variants/s4b` in the review folder is the same build without the slab connection.
- OpticsCheck: consecutive frames()/snapshots() with a changed camera block keep the temporal history; rebuild the scene in between. The QA harness only teleports for the views overview, water, glass, gallery, underwater.

## Offline renderer (photo / cinema / reference)
- Device code shared by GPU (NVRTC) and CPU (MinGW): native/scene.cuh (scene access, lights, sky; OptiX parts under
  SPECTRALGI_OPTIX), spectrum.cuh (4 hero wavelengths, CIE fit, sigmoid RGB->spectrum table fitted in offline.cpp,
  BK7/water/ice dispersion, pure-water absorption), offline.cuh (spectral PT + MIS, media, roulette-only termination,
  branching, manifold sampling mneeSun), cuda_host.h (CUDA vocabulary for the CPU build). `params` is the OptiX launch
  block on the GPU and a global host Params in offline.cpp (CRT `daylight` clash: renamed by macro there).
- CPU: native/offline.cpp (Embree workers, embree4.dll + tbb12.dll extracted with the natives), native/bidir.h:
  BPT / VCM / PPM (SmallVCM-style dVCM/dVC/dVM, merging only at surface vertices), SPPM, PSSMLT over BPT.
  Integrator ids (OfflineSettings.Integrator ordinal = native): 0 PATH, 1 BRANCHED (GPU+CPU), 2 BDPT, 3 VCM, 4 PPM,
  5 SPPM, 6 MLT (CPU). Estimator classes: PATH/BRANCHED/BDPT unbiased (strict), VCM/PPM/SPPM/MLT consistent.
- A second native Renderer instance (allEmitters: global power CDF + (instance,quad) hash) holds snapshot scenes;
  JNI offline* calls use their own lock. Settings array: OfflineSettings.toNative() (23 floats).
- Java: SceneSnapshot (.sgscene gzip), RenderQueue (spectralgi/queue/*.job, renders/<id>/ beauty/albedo/normal/denoised
  .exr, final.png, render.txt with the estimator class), PhotoMode (F9), Cinema + CinemaScreen (F10 recording, keyframes),
  OfflineSettingsScreen (GameOptionsScreen list), RenderQueueScreen (also on the title screen), ExrWriter, Lang.
- No Fabric API: mod assets are not loaded as a resource pack, so translations go through Lang (reads the jar's lang JSON).
- PBR: PbrAtlas.generate() fills spec + normal (Sobel height from albedo) for every sprite without resource-pack maps,
  per material class (profile()).

### Offline tests (work/diag, run with the built jar on the classpath)
- OfflineTest.java: offline strict vs real-time reference (`-Drtflags=33 -Ddepth=0`), `-DcpuTest=true` CPU vs GPU.
- IntegratorTest.java: each CPU integrator vs GPU PT (`'-Dlist=2,3,4,5,6'`, `-Dglass=true` caustic slab, `'-Dradius=0.02'`).
- MneeTest.java: manifold vs BSDF-only sun under water (`'-Dtime=10'`).
- QueueTest.java (run from work/diag): hand-built snapshot through RenderQueue.renderPhoto (OIDN, EXR, PNG).
- SceneRender.java (run from work/diag): `'-Dscene=<.sgscene>' '-Djobs=PATH:GPU:15,BDPT:CPU:60'` real-scene renders.
- QA hooks: `-Dspectralgi.qaOffline=true` (opens the offline settings, clicks, scrolls, saves - back up and restore
  config/spectralgi-offline.properties), `-Dspectralgi.qaPhoto=true` (F9 capture at frame 200).
- PowerShell: quote -D arguments containing commas or dots ('-Dlist=3,4', '-Dradius=0.01').
- After build-device.py always rebuild the jar before Java tests (the PTX is a jar resource).
- Noise threshold (RenderQueue.relativeError): 95th percentile over pixels of the per-pixel relative standard error
  (floor 2% of the image's mean luminance), from GPU + CPU sums, checked every 16 GPU passes or every 2 s with CPU
  workers. SPPM publishes per-iteration instantaneous estimates, MLT per-chain estimates as noise statistics. For
  VCM/PPM/SPPM it measures variance only, not the merging bias.
- Manifold sampling (OfflineSettings.manifold) is used by PATH/BRANCHED only; CPU integrators ignore it.
- work/diag/CausticRace.java: equal-time per-pixel relative RMSE against PT + manifold on an underwater sun caustic
  ('-Dms=10000' '-Dlist=3,2,5'). Measured 10 s: PT 1.00, PT+manifold .0055, VCM .78 (mean +3.5%), SPPM .28 (+2.9%),
  BDPT 9.5; 30 s r=.01: VCM mean +1.0%, SPPM +1.6% (merging bias shrinking with the radius).

### GPU versions of the bidirectional integrators
- native/bdpt.cuh is the shared core (CPU bidir.h drivers and GPU offline.cu raygens run the same code; storage via
  sinks: LocalVertices<16>, SplatList<32>, PairSink, NoMerger). native/offline.cu is a separate module (offline.ptx,
  ~6.5 MB; first load after a change compiles for about a minute, then the OptiX disk cache is used). pathtrace.cu no
  longer contains offline code.
- GPU programs: offline (PT), bdpt, accumulate, vcmLight/vcmCamera (global light vertices, per-path and per-cell
  linked lists, cell-coordinate dedupe), sppmCamera/sppmGrid/sppmPhoton/sppmUpdate, mltBootstrap/mltChain/mltPublish
  (8192 chains x 256 primary dims, 16 mutations per launch, 8 groups for noise statistics). Renderer::bidirIteration
  runs one iteration per offlineRender call (tiles of 512, light/photon chunks of 262144).
- GPU limits (documented biases, negligible in practice): BPT/MLT keep at most 16 connectable light vertices per
  subpath and MLT at most 32 splats per sample; VCM/PPM light vertex capacity 12 per light path.
- Devices: GPU runs every integrator on the GPU, CPU on the workers, GPU + CPU both (merged by sample count).
- Measured (glass caustic test, 160x108, 10 s GPU vs 20 s CPU): BDPT 4853 vs 1453 it, VCM 5970 vs 817, PPM 22916 vs 2050,
  SPPM 5353 vs 1992, MLT 22.4M vs 22.2M mutations; all within 1% of GPU PT. Real scene 800x467 20 s: SPPM 717 (GPU) vs
  106 (CPU) iterations.

### Review 2026-11-26 fixes (all batches)
- Strict: no bounce cap (maxDepth forced 0), no hard event/vertex caps (compensated roulette: PT events >= 4096,
  bdpt deepRoulette len >= 64, film loop > 256). RAY_INFINITE (1e20) marks sun/sky connections; offlineFar() is 1e19
  since review 3 (FAR_RAY 320 is real-time only).
- Camera medium: SceneSnapshot v2 cameraMedium (CameraMedium.current(): biome water tint, glass/ice) -> settings[23..24].
- Lamps under water: emitterMedium() starts their light paths in that water. Offline instance keeps every emitter
  face (gatherEmitter everyFace). Emitter hash = (instance+1, quad, index+1) triples.
- Merging uses value/|Ng.wl| (shading kernel over geometric area); SPPM visible points keep the camera wavelength state;
  SPPM medium-vertex probe follows delta chains.
- Escapes spectralise sky and sun separately (RGB->spectrum is not linear).
- MNEE: owns paths only for the sun above MNEE_MIN_SUN; Bernoulli trials effectively untruncated; dispersion
  compensation once; actual water medium.
- MLT: b re-estimated from all large steps (CPU + GPU), CPU chains publish under per-chain locks, unit = mutations/pixel.
- GPU storage limits are counted (offlineOverflow) and written to render.txt; the VCM vertex buffer regrows and the light
  pass is redone on overflow. render.txt is a full manifest (RenderQueue.manifest).
- Advanced integrators use the PT pixel filter (pixelSample / filteredSplat). AOV + motion pass (Renderer::aovPass) for
  GPU bidirectional and CPU-only runs.
- Cold start: RenderQueue worker calls NativeBridge.loadOffline(); QA -Menu + -Dspectralgi.qaTitleQueue=true.
- Headless tools must not touch game classes: keep game-dependent code out of SceneSnapshot/RenderQueue paths used by
  tools (CameraMedium.java); JNI calls that touch CUDA must go through withOffline (context + exceptions).

### Review 3 fixes (2026-11-26 evening; review text in the session, partial work in work/claude-partial)
- BSDFs are spectral: evalBsdfParts (bsdf.cuh) splits each channel into spec*(F+(1-F)f0)+diff*d*(1-f0); offline.cuh
  bsdfSpectrum upsamples d and f0 as reflectance spectra (passive per wavelength; old RGB-value upsampling reached 1.74
  at 700 nm for a red diffuse). PT: evalScatterSpectral; bidir: evalDirS / importanceS / pdfDir. spec() = lights only.
- Bidirectional vertices keep the original shading normal (makeBsdfRaw); orient() applies the ns->ng fallback per
  evaluation from the camera-side direction (radiance: `from`, importance: `to`).
- Water (any dielectric solved on a wave normal) on light paths: specularEvent multiplies |wo.Ns||wi.Ng|/(|wo.Ng||wi.Ns|)
  with Ns = Hitinfo.nopt from interfaceSpectralN (the normal actually used after fallback).
- Media are regions of space (offline.cuh): haze = sphere 96 around the camera, fog = below its top within a sphere of
  512, water/glass that escapes the geometry = up to the snapshot's bounding sphere (openWaterEnd; was 16 blocks per ray).
  One freeFlight() for PT, bidir advance() and (via mediumSpan/fogTransmittance) shadow rays; invalid candidates are
  dropped before the earliest event is taken. makeLights: sun/sky disc radius max(sceneR, |cam-center|+atmosphere)+16.
  Escapes from inside a medium have weight 1 (no light strategy reaches them). offlineFar() = 1e19.
- Emitter medium: EmitterMedia.java marks every kind-5 quad at upload/snapshot (vertex alpha: all 0 air, 3+tint water,
  255 unknown); host decodes into LocalEmitter.outside -> Emitter.ident.z; bidir::emitterMedium reads it, unknown ->
  mediumAt() (6 axis rays, dielectric faces vote, opaque faces stepped through). JNI offlineMediumAt uses the same probe
  (__raygen__mediumAt, 13th offline program) for keyframed cinema cameras.
- Fixed-capacity stores are reservoirs (LocalVertices<16>, SplatList): weight seen/K, hash-of-item choice (MLT stays
  deterministic). overflow[] counts are "subsampled" (manifest key `subsampled`), cleared per job.
- MLT samples the film over the image grown by the filter radius (Camera::filmMargin/filmArea, OfflineParams.filmArea);
  light tracing accepts film points in that margin. Config.lightPaths is a float.
- Noise statistics: sumSq = (sum r^2, g^2, b^2, n); SPPM/MLT publish moments n(mean^2+(n-1)V); MLT CPU weights chains by
  mutations and adds b's relative variance (mltLarge = 3 floats per chain, OfflineParams.mltBRelVar). Java relativeError:
  sqrt(sum_c Y_c Var_c)/max(Y, floor), max(p95, p99.5/4). CPU PT passes advance through a generation barrier.
- Water waves: Params.wavePhase (wavePhases(originX, originZ) on the host, every Params incl. CPU) keeps waves a function
  of the world position. Params.atlasUvHeight = block-atlas rows per unit v (entity textures appended below).
- Real time: the last vertex without a terminal segment gives NEE weight 1 (soleNee); the walk queue grows to 1.25x the
  previous frame's demand (start counter read back with the exposure, 2.5..6 per pixel).
- Snapshot v3: atlasUvRows, HDRI (normalised, from NativeBridge.hdriData) -> offlineHdri; CPU scene carries the HDRI.
  Emitter CDF: 95% power + 5% uniform, float CDF strictly increasing. CPU merge uses OFF.maxDepth.
- Cinema: keyframe up = right x forward; previous camera rebased to the frame's origin; camera medium from
  offlineMediumAt (recorded frames keep the under-water flag); real section deletions recorded as count 0 (replayed
  as removals; JNI offlineSection with count 0 removes).
- Weak absorbers (max sigma <= .5) upsample sigma itself: effective-sigma error vs the RGB model 0.1-3% (transmission
  upsampling was 58% for glass, 28% for ice). This changes offline water/glass colour slightly (closer to real time).

### Entities in offline snapshots (EntityCapture.java, EntityQa.java)
- Only at F9 / recording start / recorded frames (render thread): EntityRenderDispatcher.render into a recording
  VertexConsumerProvider (QUADS layers; texture via reflection on intermediary names field_21403 / field_21406 /
  method_23564, Yarn names, then toString). Block-atlas layers (held items/blocks) keep UVs and Materials.at() (held torch
  = emitter); other textures are read from GL once and shelf-packed below the block atlas (kind 4 cutout); PBR rows get
  defaults. First person: the camera entity's body is dropped, its block-atlas emitters kept (held light works).
- One entity section per snapshot, key (camera section x, y + 8192, z); native keyY() maps y >= 4096 back (rebuild,
  emitters, bounds, CPU offsets). Recordings reserve 512 atlas rows; new textures go to textures.bin.gz (time, x, y, w,
  h, rgba) and are applied during replay; the entity section is a changed section when it changes, count 0 when the key
  moves or no entity is left. -Dspectralgi.entityRange (default 48 blocks).
- Later: first-person body casting shadows but invisible to camera rays (needs a per-quad flag in native).

### Review-3 tests (all passed 2026-11-26)
- work/review3/probe.cpp (CPU build of the device code, `g++ -std=c++17 -O2 -DNOMINMAX -D_WIN32_WINNT=0x0A00 -static
  probe.cpp`): passivity per wavelength, 11.54 deg normal pair, water adjoint 1.24082, sun disc support, haze+fog
  escape probability, MLT edge/corner = 1, waves across origin 2048, reservoir mean, weak-absorber accuracy.
- work/diag/Review3Test.java: coloured + normal-mapped room and an under-water lamp (marked / probed): BDPT, MLT within
  0.3% of PT per channel, VCM within 1.8% (radius bias). Old jar: under-water lamp BDPT +3.1% red.
- work/diag/HdriTest.java (CPU/GPU 1.000), EntityQaCheck.java <game dir> (torch photo / no torch ~28x at night; GPU PT,
  CPU PT, GPU BDPT agree to 0.1%). MneeTest/IntegratorTest/OfflineTest/QueueTest unchanged in use (MneeTest reads the
  new sumSq layout).
- Entity QA (throw-away copy, never the real save): work/qa-review3/game = copied .fabric, config (640x400, 64 it),
  mods, options, saves/Spectral Atrium; `Launch.ps1 -Qa -Frames 520 -GameDirectory <copy> -JvmOption
  @('-Dspectralgi.qaEntities=true','-Dspectralgi.qaWorldTime=18000')`, then `-Menu -GameDirectory <copy> -JvmOption
  @('-Dspectralgi.qaTitleQueue=true')` renders both photos and the clip (cow appears via textures.bin.gz).
- Real-time suite old vs new jar (2560x1600, optix_p50): within +-0.7% except water +3.2% (water-no-caustics +0.2%).
  Offline BDPT/MLT throughput -16..-20% (per-wavelength BSDF evaluation).
- PowerShell 5.1 Set-Content -Encoding utf8 writes a BOM: javac rejects it (write via [IO.File]::WriteAllText).

### 2026-11-26 late: DLSS 4.5 RR, sun/sky realism, real-time entities
- DLSS Ray Reconstruction: SDK 310.9.16 (official github.com/NVIDIA/DLSS tag v310.9.16) in work/sdk/dlss-310.9.16
  (headers incl. new nvsdk_ngx_loader.h / helpers_cuda / helpers_d3d / helpers_dlssd_d3d, nvsdk_ngx_s.lib,
  nvngx_dlssd.dll 310.9.16 signed by NVIDIA). build-ngxbridge.ps1 now defaults to it; work/sdk/dlss = old 310.5.3.
  ngxbridge sets RayReconstruction Hint Render Preset F ("RR2", the DLSS 4.5 RR model) for every quality mode.
- Sun/sky (scene.cuh, real time and offline): sunTransmittance uses optical depth per air mass .12/.19/.33 (Rayleigh +
  aerosol + ozone), white at the zenith, orange ~10 deg, red at the horizon; sun zenith irradiance (13.5, 12.6, 11.4)
  (SUN_ZENITH_G; was 4.2 green) so direct:diffuse on a horizontal surface is ~5-6:1 at high sun; skyLevel(sunY) ramps the
  day sky up to ~30 deg elevation. Exposure adaptation .70 (post.cu and pathtrace.cu; was .80): noon reads brighter
  than dawn. OpticsCheck's absolute sun constant is 12.6.
- Vanilla's sun sprite (a 33 degree square) is replaced by SunTexture.java: 0.53 degree disc with limb darkening + faint
  aureole in vanilla's sun quad (texture minecraft:textures/environment/sun.png re-registered; -Dspectralgi.realSun=false).
  Real time keeps vanilla's sky (clouds) behind the traced image: pathtrace.cu primary misses have alpha 0.
- Real-time entities (LiveEntities.java, every traced frame): EntityCapture (range 32, liveEntityRange) uploaded as one
  section (camera section, y + 8192); host gives entity instances visibilityMask 2 (VIS_SECONDARY), the camera pass traces
  with VIS_PRIMARY (scene.cuh trace(...,mask)), so vanilla rasterizes entities while shadows, reflections, refraction,
  GI and held lights (torch = kind 5 quads -> light table) use them. First-person body included (shadow + reflections,
  invisible to the camera). Entity textures go to 512 rows below the block atlas (NativeBridge.atlasRows, PBR rows
  defaulted); -Dspectralgi.liveEntities=false off. QA: EntityQa -Dspectralgi.qaHoldTorch=true (+qaHeld=torch|air) in the
  throw-away game copy; night torch vs none: floor near the player +24..+30 (sRGB) brighter.

### 2026-11-27: integrator investigation on the user's underwater photo (scenes/photo-20261126-130142.sgscene)
- Tools (work/diag): SceneCompare.java (renders a snapshot with a queue job's settings, raw-EXR region means;
  '-Djobs=none' '-Dextra=a.exr@WxH,...' only compares), DispersionTest.java (controlled pool, PT vs BDPT/VCM per channel
  with standard errors, -Ddisp, -Dunder), MneeTest.java (-Dunder, -Dwalls pool with walls/rim, -Dlift, -Dtime),
  WaterFaces.java (water quads of a snapshot), ImageDiff.java (screenshot grid diff).
- Bidirectional integrators are fine: in the controlled underwater pool BDPT/VCM match PT within 1 sigma with and without
  water dispersion. On the real scene, dispersion makes even PT vary ~2% between seeds: the earlier colour differences
  of VCM/BDPT were mostly that noise. Plain PT (manifold off) is the reference; BDPT agrees with it.
- Manifold (MNEE) fixes: Newton roots are polished to float precision (up to 3 extra steps that lower the residual) and
  roots are "the same" within 1e-4 block (MNEE_SAME_ROOT2 = 1e-8); before, 1e-3 merged neighbouring roots near caustic
  folds (too dark) and 1e-5 without polishing split one root (too bright: the 1/p estimate depended on the tolerance).
  Beam compression uses central differences of relative landing offsets (mneeOffset). Water wave phases now include the
  time terms, reduced mod 2 pi in double on the host (wavePhases(originX, originZ, time, out)): float time ~1e4 s made the
  waves a staircase in position (real time too).
- Still open: with all that, MNEE on that scene is -7% in two image regions (left pool wall area, -4% bottom right),
  -2.3% green / -4.2% red overall against a 5-minute plain PT; the controlled pools (flat, walls, camera above/below,
  y 61, time 4e4) agree within noise. Diagnostics (strict=false): clampRadiance -3 keeps the owned BSDF paths (double
  count), -4 drops mneeSun (owned part = plain - drop). Until found: manifold off for reference renders.

### 2026-11-27 (later): review 4 - integrator checks, Adaptive integrator, picture presets
- Sun cone precision (all GPU bidirectional integrators, -1.3% sun): 1 - cos(0.27 deg) = 1.1e-5 is ~180 float ulps, so
  `dot >= cosMax` tests and cones sampled from cos lost directions sampled inside the cone (fast-math rounding). KeyLight
  now carries oneMinusCos (SUN_1MC / MOON_1MC); inKeyCone tests the chord |d-axis|^2 <= 2(1-cos); sampleKeyCone builds
  directions from 1-cos; NEE / emission use keyRadianceSampled (no rim test). Found with work/diag/MltCheck.java
  (-Dnowater=true: open sunlit floor, BPT/VCM were 0.988 of PT; now 1.0000). CPU BDPT was always right.
- Bidirectional diagnostics (strict=false, clampRadiance): -5 camera paths alone (s=0), -6 light sampling alone, -7 light
  tracing alone, -8 / -9 light sampling sun only / no sun (PT: -8/-9 as light-only sun / no sun). Env
  SPECTRALGI_BIDIR_DEBUG=1 prints light-sampling statistics of GPU BPT (techStats) at iterations 200 and 2000.
  CPU workers do not see these flags (their settings copy).
- PSSMLT: the target was the luminance of the splats clamped at 0; spectral samples have negative RGB channels, so
  blue-heavy states had f <= 0 and were never accepted (sunlit water: ROI at 13-23% of PT). Now luminance weights on
  |r|,|g|,|b|. Chains were also stuck on single sun-through-water paths (f ~1e5 x typical: one pixel held most energy):
  target min(f, cap), cap = 4 x p99 of the non-zero raw f of the EVEN bootstrap samples, b' and chain seeds from the
  ODD ones (independent of the cap). Pool tests: MLT +3..8% within its (large) noise; still the weakest choice for
  sun + water scenes.
- Verified (work/diag/DispersionTest.java '-Dlist=2,3,4,5,6', pool above / under water, radius .05): VCM -0.6/+0.5%,
  PPM -0.6/+0.9%, SPPM +1.0% (merging bias, shrinks with the radius), BDPT within noise.
- VCM iterations: wavelength packets follow a randomly shifted golden-ratio sequence (iterationWavelengths): unbiased,
  stratified over iterations (independent packets tinted whole iterations). vcmPass keeps a grown vertex buffer across
  iterations (it used to shrink back every iteration and redo the light pass after each overflow).
- Adaptive integrator (offline id 7; OfflineSettings.adaptive, default; adaptiveMerging = consistent with VCM, else
  unbiased PT/BPT only; native settings[25]). host.cpp adaptiveIteration / adaptiveDecide, guide.cuh, guide fields in
  OfflineParams. Per iteration ONE candidate (0 guided PT via __raygen__offline with ptImage, 1 guided BPT, 2 guided VCM;
  VCM radius shrinks with VCM's own iteration count) adds one sample per pixel to bImage -> __raygen__accumulate
  (also per-candidate luminance moments in candStats). Schedule: 4 warm-up BPT iterations (not counted), rounds of 4
  (later 2) iterations per candidate, then the best efficiency 1/(mean relative variance x ms) for 96 iterations.
  Guides: spatial hash (2^17 slots, cell .5 blocks near the camera, doubling per distance octave beyond 16, max 64) of
  64-bin equal-area direction histograms; radiance guide trained from light-subpath vertices (photons), importance
  guide from camera vertices (importons, also from guided PT); __raygen__guideBuild rebuilds the tables after
  iterations 1..16 and every 8th until iteration 256 (training stops there). Mixture a p_bsdf + (1-a) p_guide with
  a = .5 in cells with >= 32 records, 1 otherwise and for alpha < .01 lobes; 10% uniform floor. MIS everywhere uses the
  mixtures (scatter fwd/rev, connect cFwd/cRev/lFwd/lRev, directLight, connectCamera, GridMerger). Sun disc of light
  paths: 64x64 histogram trained by path score = sum flux x importance density of the cells reached; uniform share .3;
  sunDiscDensity enters emissionPdfW in emit / illuminate / escapeRadiance (escape projects the ray origin: a bin
  boundary between origin and surface is a ~1e-5 event). Guides never act at delta events and are wavelength
  independent. CPU workers of an Adaptive job run unguided PT (offline.cpp maps id 7 -> 0, guide pointers cleared).
- Adaptive details settled by tests (AdaptiveTest, equal 15 s, relative MSE against 120 s references): guided PT trains
  the radiance guide itself (practical path guiding: L / pdf per sampled direction, guideAccP, merged with the photon
  sums as count-weighted normalised distributions); first light / camera vertices give no direction records unless a
  specular event came first (direct light is light sampling's / light tracing's job; through water it is not);
  warm-up and exploration iterations only measure (measureOnly: candidate statistics, no image samples; pass count =
  image iterations); first round 8 iterations per candidate, later 2; < 16 measured iterations halve a candidate's
  efficiency; 1.2x hysteresis; VCM must beat the best unbiased candidate by 1.5x (its merging bias is not in the
  variance). Results (relMSE, lower is better): room PT .00083 / guided PT .00071 / Adaptive .00075-.00079 (picks PT);
  pool under water PT 1.18, guided PT .36, BPT .086, guided BPT .018-.022, guided VCM .017; pool seen from above
  (SDS) PT 1.33, VCM .0103, guided VCM .0020 (5x), BPT 7.6.- Decision statistics: per pixel the mean squared error of one iteration around the POOLED mean of all candidates'
  measured iterations (a candidate that keeps missing the light has a small sample variance but a large error around
  what the others find); exploitation periods grow 16/32/64/96 iterations; VCM margin 1.25x. Exploration PT iterations
  seed from the global iteration (offline.pass counts image iterations and stands still while exploring: identical
  seeds once made PT look noise-free). User's underwater photo (640x360, 60 s, relMSE vs a 300 s plain PT; the reference
  is firefly-dominated, compare the order only): PT 1108, Adaptive unbiased 503, Adaptive consistent 582 (picked
  guided PT before the margin change), manual VCM 212. Per iteration there: PT 8 ms, BPT 61 ms, VCM 52 ms.
- UI notes: GameOptionsScreen cannot be rebuilt with clearAndInit (its layout keeps adding bodies: 23 -> 240 buttons);
  OfflineSettingsScreen.relayout() opens a fresh screen on the same settings object. F7 (SettingsScreen): row height
  21..24 from the screen height (8 rows fit 720p at GUI scale 3), status line trimmed, option labels refreshed every
  tick (the Adaptive preset changes them live).- Offline settings screen is hierarchical (mode -> integrator -> its options -> stop -> output -> scene; relayout via
  clearAndInit). Old job files without `mode`: integrator PATH -> Adaptive, anything else stays Manual.
- Real-time picture presets (Presets.java, F7 top row): Performance / Balanced (old defaults) / Quality / Cinematic /
  Adaptive / Custom (any manual change). Adaptive classifies the view each second (sky light >= 12 and day = open
  sky; else, or under water = enclosed) and walks a cost-ordered ladder of (DLSS mode, bounces, cache, flags) rungs
  from the GPU time EMA (down over budget, up when the better rung is predicted < 85%), at most every 3 s.
  Old settings files with hand-set bounces/flags/dlssQuality/neuralCache and no preset load as Custom.
  Fixes after play (11-27): Ultra Performance removed from the ladders (warped / smeared reconstruction), DLSS mode
  changes at most every 10 s (each resets RR history), depth changes every 3 s; scene class needs three agreeing 1 s
  checks with sky-light hysteresis (open >= 13, enclosed < 10); step-up predictions use the rung's time measured in
  the last minute, a rung over budget is blocked 30 s. RenderQueue prints progress (+ Adaptive summary) every 30 s.
  No neural cache in the Adaptive ladders. host.cpp render(): changes of bounces, dispersion (4) or the cache (128) no
  longer invalidate the temporal / DLSS history (they reset it on every preset step: the flicker the user saw at 3x).
- Tests: work/diag/AdaptiveTest.java ('-Dscene=room|pool' '-Dunder=true' '-Druns=PT,BPT,VCM,AC,AU' '-Dvol=false'),
  MltCheck.java ('-Did=6' '-Dnowater=true' '-Dcpu=true' '-Dclamp=-6' '-Dlarge=1' '-Dturb=0').
### 2026-11-27 (evening): tile-local Adaptive, pause / resume
- Adaptive is now tile-local (host.cpp adaptiveIteration / adaptiveDecide, offline.cu __raygen__tilePT / tileBidir /
  tileStats): every 16x16 tile runs per iteration either guided PT (k = 1..4 samples per pixel, written straight to
  sum/sumSq) or the guided bidirectional estimator (bidirMode 1 VCM, 3 = connections + light tracing only for the
  unbiased setting) over one shared light pass (light paths = clamp(bidirectional pixels, 32768, 262144)).
  Exactness: the technique set of a pixel is fixed before the iteration; MIS over that set only (PT weights in PT
  tiles, VCM weights in bidirectional tiles); addFiltered drops light-tracing splats on pixels whose mode is not 1,
  so each (path, pixel) pair keeps a partition of unity. Importons come only from bidirectional pixels
  (OfflineParams.ptTrainLight = 0), so light-path and sun-disc guiding aim photons at the hard tiles.
  candStats: [mode][pixel] x (sum l, sum l^2, n); __raygen__tileStats: per tile the per-sample MSE around the pooled
  mean of both modes relative to (mean^2 + (5% tile mean)^2). Schedule (relative to the start): 0-3 all bidirectional
  measuring, 4-19 all PT measuring, then 8 image iterations + 1 measuring iteration in which a checkerboard half runs
  its other mode (tileMode 2 = idle), decisions after every second measuring iteration. Tiles start bidirectional;
  PT needs >= 16 measured samples per pixel and 1.25x the efficiency (back to bidirectional at 1.1x); k = round(
  sqrt((R_PT/c_PT) / median(R_BD/c_BD))) (Lagrange optimum n ~ sqrt(R/c)). Costs: timed PT / bidirectional launches.
  The reference per pixel is the two modes' means with EQUAL weight (count weighting let 16 PT samples define the
  truth). Heavy tails (rare sun-through-water fireflies of PT) hide in few samples, so two guards: (1) z-test of the
  tile means: a mode darker by > 3 standard errors AND > 5% is out (5%: VCM's merging blur is not missing light);
  (2) caustic share: with merging, a tile whose bidirectional light is > 10% merged from photons that came through a
  specular event right before the vertex (Vertex.delta; GridMerger.caustic -> candStats[.][4]) stays bidirectional.
  A largest-sample dominance statistic (tileStats[9,10]) is computed but not used (it flagged a sunlit room's
  indirect light). candStats stride 5 (S1, S2, n, max, caustic), tileStats stride 12.
  AdaptiveTest (160x100, 15 s, relMSE): pool from above AC .0036 / forced VCM .0030 (was 1.67 with PT tiles in the
  image); pool under water AC .021 / forced VCM .017-.023; room AC .0010 / PT .0007 (all tiles end PT; the gap is the
  measuring iterations and per-iteration host overhead at this tiny size).
  Tests: adaptiveMerging 2 = all PT, 3 = all BPT-style, 4 = all VCM (AdaptiveTest runs GPT, GBPT, GVCM).
- Pause / resume (RenderQueue.Checkpoint, renders/<id>/checkpoint.bin, gzip): written when a photo job is stopped
  and every 5 minutes (crash / closed game), with the merged GPU + CPU sums, AOV sums, pass count, iteration index and
  seconds; offlineResume uploads them after offlineBegin (seeds and VCM radius continue from the iteration index; the
  Adaptive state and guides start over: still unbiased). Settings + size must match (signature), else it is ignored.
  Not for SPPM, PSSMLT or cinema jobs. Deleted when a job finishes. The signature leaves out settings that do not change
  the estimate (Checkpoint.NOT_IMAGE: samples, timeLimit, noiseThreshold, stopMetric, denoiser, png, exr, fps, devices) and
  older forms are accepted: adding stopMetric made every saved checkpoint unusable once (a resumed job restarted at 0).
- Real-time Adaptive preset: Ultra Performance is back as the last rung (user request); the neural radiance cache is
  ON in every rung (never toggled; QA copy 1280x720 DLSS Performance: GPU p50 +3-5%, GPU p95 -11..-13%, frame p95
  -33..-44%, fps +1-3%, same picture). host.cpp render(): only bounce and cache (128) changes keep the history in real
  time; dispersion (4) and every change in the reference mode (32) still reset it (OpticsCheck "Prism spectral split"
  failed when dispersion kept it).
- Real scene (photo-20261127-113400, 640x360, 60 s, against a 10 min forced-VCM reference): relMSE / clamped(1) /
  pixels off by >3x: forced guided VCM 2.77 / .052 / 604, tile Adaptive 6.9 / .047 / 747, forced guided PT 30 / .141 /
  3723, plain PT 56 / .135 / 2904. Adaptive has the lowest base noise; the PT tiles it keeps add a few fireflies.
  Tools: work/diag/ExrMse.java (-Dtiles=true: error map per 16x16 tile), CheckpointTest.java (pause / resume / finish).
  OfflineSettings.adaptiveForce (property, tests only): 2 / 3 / 4 = all PT / BPT / VCM tiles.
### 2026-11-27 (night): Adaptive v2 - photon-owned caustics in PT tiles, variance-aware guiding, error metrics, queue UI
- PT tiles of the consistent Adaptive own no caustic path any more (offline.cuh NoPtMerge / offline.cu PtCaustics):
  paths whose LAST non-delta vertex y is followed by >= 1 specular event and then the sun / moon / a lamp go to pure
  caustic photons (bidir::Vertex.caustic: first non-delta light vertex after >= 1 delta event, small source), weight 1:
  y a surface -> merging at y (second grid chain causticHead/causticNext); y a medium vertex reached straight from a
  SURFACE vertex x -> connection x -> y (list causticMedium, M=2 uniform picks, weight Nc/(M N)); y a medium vertex
  seen straight by the camera -> light tracing (ptCausticSplat, masked to mode-0 pixels, added to each PT sample of the
  iteration in __raygen__tilePT); y a WATER vertex behind a specular event or straight after another medium vertex ->
  volume merging of the pure caustic medium photons at y (PtCaustics::mergeVolume: sum phase x beta / (sigma_s(lambda)
  4/3 pi R^3 N), own grid mediumHead with cell 2R chained through causticNext, R = 3 x mergeRadius x i^((alpha-1)/3),
  PATH_MVOL; env SPECTRALGI_VOL_SCALE for tests); other medium vertices there (haze, fog) -> PT keeps them. (Connections
  from medium vertices too, weight 1, were tried and removed: point-to-point in a volume has infinite variance, 1/d^2,
  with no merging partner; the user's 1280x720 job showed the noise RISING with time, 0.25 -> 0.30 after 25 min, 6085
  water pixels each held up by one sample ~3x their whole sum - work/diag/CheckpointNoise.java reads a checkpoint.
  Removing them did NOT stop the rise: bisection (SPECTRALGI_PTC_OFF, dispersion off, 150 s) showed every class left
  to PT that ends "medium vertex -> refraction -> sun" is the heaviest tail (a phase sample must hit the refracted sun,
  ~1e-4 per sample, 1e4x the mean; relMSE grows when surface connections or merging are switched off), and with a
  camera above water every water vertex is behind the surface. Volume merging fixed it: the user's scene (640x360,
  Adaptive, their settings) noise 0.43 -> 0.19 falling over 240 s, relMSE 0.024-0.027 (was 0.12-0.15 and the noise rose
  from 90 s on); pools unchanged within 0.1-0.15% (independent of R: 1.5x / 3x / 6x give the same means).) PT's own BSDF hits of these paths get
  weight 0 (flags PATH_SURF / PATH_MSTRAIGHT, set at continuation). Every path has one last non-delta vertex: a
  partition, so no MIS is needed between PT and the photon estimators. PT tiles then run with the iteration's
  wavelength packet (iterationWavelengths). Manifold sampling (not used by Adaptive anyway) keeps only medium vertices
  behind a specular event.
- Light pass: runs whenever PT tiles merge (bidirMode 4 = caustic photons only: paths end at their first non-delta
  vertex, only caustic vertices stored) or bidirectional tiles exist (bidirMode 1/3, caustic ones chained as well);
  light paths clamp(256 x merging tiles, 32768, 262144). Caustic merging switches off after 8 passes without a caustic
  photon (re-checked every 64 iterations). Caustic photons are left out of the camera-side radiance guide
  (causticOwned); PT tiles record importance (GUIDE_IMPORTANCE) so the sun disc aims at where they merge.
- Guide training (OfflineParams.guideSecondMoment, env SPECTRALGI_GUIDE_MODE): 0 (default) mean, PT trail records
  w L / pdf; 1 variance-aware (Rath et al. 2020) (w L)^2 / pdf with sqrt per bin in guideBuild; 2 the same without the
  throughput factor. w = throughput before the vertex x tile relMSE weight (OfflineParams.tileRel = mean / max(tile
  mean, 5% mean), set at every decision). A/B (median per-pixel error, 15 s): room mean .029 / variance-aware .033,
  pools equal (.0102-.0104, .0084-.0085): with the caustic light owned by the photon estimators the guide only sees
  smooth indirect light, which the square root flattens. Importance records (PT tiles and bidirectional camera paths,
  Config.rel) carry the same rel weight.
- Costs: per-sample EMAs only from launches over >= max(8, T/8) tiles; the light pass is charged per need (PT: the
  caustic-only rate cCausticPath x paths x PT share; bidirectional: the rest). Charging by pixel share made a
  measuring iteration's full VCM pass look like PT cost (PT 2.3x too expensive, lost every decision).
- adaptiveForce / adaptiveMerging: 2 all PT with caustic estimators, 5 all PT without (old GPT), 3 BPT-style, 4 VCM.
- Bidirectional tiles pay the full light pass's fixed extra cost (msFullPass - caustic-only cost of the same paths, or
  all of it without caustic merging) shared by the bidirectional tiles there are (adaptiveDecide cBD); measuring
  iterations every 8 image iterations, doubling to 64 while decisions change nothing (AdaptiveState.period).
  Controlled scenes (15 s, median per-pixel error): pool above Adaptive .0106-.0108 / all-PT .0102-.0103, under water
  .0079-.0090 / .0085, room .031-.034 / .029-.033: within ~5-7% of the best single strategy (measuring overhead).
- Volumetric caustic MIS (after a real-scene check): light tracing of medium photons to PT pixels uses the balance
  heuristic with the PT camera path and its k samples (splat weight 1/(1+k wLight), connectCamera returns wLight; PT
  weight 1/(1+p_light dVC/k) with dVC = N d^2/(pixelPdfW pdf) x |cos out/cos in| per refraction, PATH_MCAM /
  PathState.vcDVC); connections from a surface x use MIS against merging at x of photons that scattered once after a
  caustic chain (Vertex.causticScatter, R = pA(y->x) pi r^2 Nc/M; 1/dVCM of the photon is its area pdf). Weight-1
  versions of both had infinite variance (1/d^2 as the photon nears the camera / x): single pixels at 1000x.
  Diagnostics: SPECTRALGI_PTC_OFF bits 1 light tracing, 2 connections (+ their merging), 4 surface merging, 8 volume
  merging off (each hands its paths back to the path tracer).
- Real scene photo-20261127-160135 (640x360, 60 s, the user's job settings, vs 10 min forced VCM): clamped relMSE /
  pixels >3x / mean ratio: final Adaptive .0185 / 402 / 1.002 (earlier builds .0192-.0194), all-PT tiles .0226-.0233 / 352-392 / 1.000,
  forced VCM .0301 / 190 / 1.007, old Adaptive (deployed 13:55 jar) .0341 / 652 / 1.002. Unclamped relMSE there is a
  lottery of sun glints reflected into the haze (guided PT finds them ~17x more often with 1/17 the weight; plain PT
  16854 spp and the VCM reference almost never: the reference is not converged on them - ExrPixel.java,
  ExrOutliers.java in work/diag). Controlled pools (references converged): all-PT tiles with the photon estimators
  .0007 (above) / .0001 (under water) vs forced VCM .0094 / .0044 and all-PT without them 1.49 / 1.05.
- MLT: not adopted. Metropolised VCM light subpaths need MIS with MCMC densities (not computable per tile); MCMC
  photons for the PT tiles' weight-1 estimators would be MIS-free but conflict with the per-iteration wavelength
  packet (the target would need a second, fixed-wavelength trace); the guided sun disc already lands 47% (pools)
  / 15-19% (the user's scene) of the light paths as caustic photons, the open question for a later MCMC test. relMSE-aware allocation (tile k ~ sqrt(R/c)) and the relMSE-weighted guides
  do the "effort where the relative error is" part deterministically (no start-up bias, no correlated photon maps).
- Error metrics (RenderQueue.Metrics, every 2 s with the live preview): noise (p95 rule), relMSE = mean V/(mean^2 +
  floor^2), MAPE = mean sqrt(2/pi) sqrt(V)/max(mean, floor), RMSE = sqrt(mean V)/image average (floor 2% of the
  average); from the estimator's own variance, no reference (consistent estimators: variance only). Stop metric
  (OfflineSettings.stopMetric NOISE/RELMSE/MAPE/RMSE, threshold noiseThreshold; thresholds()); without a sample or time
  budget the progress is estimated from the error's convergence (1/sqrt(n), relMSE 1/n), shown as "≈x%".
- Queue UI: rows numbered with ▲/▼ to reorder (Job.order, saved; the worker takes the first pending job), Import
  (LWJGL tinyfd dialog, .sgjob zip: job.properties + scene.sgscene or scene/ folder -> spectralgi/imported/), Job screen:
  settings (read-only while rendering: OfflineSettingsScreen(parent, job, true), every option inactive, nothing saved),
  View image (PreviewScreen: live tone-mapped preview every 2 s, final.png when done, metrics), move up/down, Export
  (default spectralgi/exports/<id>.sgjob). QA: -Menu -Dspectralgi.qaQueueUi=true [-Dspectralgi.qaDir=...] (QueueQa:
  screenshots of every screen, export/import round trip, a 25 s live render of the imported job, then quits).
