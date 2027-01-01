# SpectralGI development log

The dated working notes of the project up to the v0.1 pre-release: what was built, why, what was measured and what
was tried and rejected. Read the section of a subsystem before changing it. Newer notes go to the end.

The notes were written before the project moved to git (2026-12-05) and use the paths of that workspace:

| In these notes | Now |
| --- | --- |
| `outputs/SpectralGI` | the repository root |
| `outputs/Spectral-1.21.1` | the development instance (`instance` in `local.properties`) |
| `work/diag/*.java` | `tests/*.java` |
| `work/review3/probe.cpp` | `tests/native/probe.cpp` |
| `work/shaderpacks` | `tests/shaderpacks` |
| `work/promo`, `work/promo2`, `work/promo3` | `tools/promo` (tools), `<data>/promo`, `<data>/scenes` (inputs and results) |
| `work/look/run.ps1`, `work/stability/run.ps1` | `tools/qa/shots.ps1`, `tools/qa/stability.ps1` |
| `work/adaptive2`, `work/adaptive3` (`run.ps1`) | `tools/bench/run.ps1` |
| `work/qa-review3/game` ("the QA copy", "the coast copy") | the throw-away QA game directory (`qaGame`) |
| `work/sdk`, `work/java`, `work/msvc`, `work/libs` | `<deps>/sdk`, `<deps>/java`, `<deps>/msvc`, `<deps>/libs` |
| `work/backup-*`, `work/diag/test-*.jar` | git history (the folder backups were imported as commits) |

## Workspace notes as of 2026-12-05

Source: `outputs/SpectralGI` (native/ = OptiX device + JNI host, src/ = Fabric 1.21.1 mod, tools/ = build + tests).
Game instance: `outputs/Spectral-1.21.1` (Launch.ps1). Backup of pre-lighting-rework source: `work/backup-before-lighting`.
Backup before the review-3 fixes (2026-11-26): `work/backup-before-review3` (native, java, tools, assets).
No git on this machine. Python is not on PATH; use
`%USERPROFILE%\.cache\codex-runtimes\codex-primary-runtime\dependencies\python\python.exe`.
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

### 2026-11-27 (late night): photo / video night - k allocation, warm start, OIDN guides, upscaling denoiser
- Equal-time check (user's 113400, 18 min, 640x360 2x2-down vs a 10-min VCM reference): new build relMSE .088 / clamped
  .0255 / pixels >3x off 41, old build .499 / .0406 / 905. Old: green spectral speckles; new: fine grain left by OIDN.
- k allocation (adaptiveDecide): with < 10% bidirectional tiles the old balance against "the median bidirectional tile"
  had no reference and every PT tile sat at the cap (user scene: mean 3.82 of 4); now k_t = clamp(round(3 sqrt(R_t) /
  mean sqrt(R)), 1, 8) among the PT tiles (Lagrange optimum at equal cost per sample, mean 3). 60 s: est. relMSE .054 vs
  .0595. Decisions need >= 4 measured samples per pixel in BOTH modes (1-2 flipped hundreds of tiles at random).
- AOV pass (Renderer::aovPass): 4 rounds x 8 spp = 32 spp (offline.pass = 8 x round), cleaner albedo/normal guides.
- OIDN (Oidn::denoise): albedo and normal are prefiltered by their own RT filters (in place), then the beauty filter
  runs with cleanAux=true: removes the fine spectral grain the noisy guides let through (same data, clearly cleaner water).
- Adaptive warm start for cinema (NativeBridge.offlineWarmAdaptive, Renderer::setAdaptiveWarm; host.cpp
  adaptiveIteration): 0 cold; 1 keep guides, sun-disc table, tile decisions, k, costs, relMSE weights, no measuring at
  all; 2 keep guides only, decide again after the full measuring warm-up. Cinema: frame 0 cold, then 1, every 24th 2.
  Each frame is still an independent unbiased/consistent estimate (all carried state comes from earlier frames).
  20 s frames: relMSE cold .11-.14, warm frozen .087/.095 (-28%), guides-only .114.
- Video post-process: Renderer::denoiseUpscale (OptiX TEMPORAL_UPSCALE2X, guide albedo + normal + flow at the input
  size, previous output / output and internal guide layers at 2w x 2h, hdrAverageColor from
  optixDenoiserComputeAverageColor; JNI NativeBridge.denoiseUpscale, NativeDenoise.upscale). Cinema writes
  frame-NNNNN.aov with -Dspectralgi.cinemaAov=true (int w, h, float exposure, then beauty, albedo, camera-space normal 3wh
  each, motion 4wh, renderer row order) and skips finished frames with -Dspectralgi.cinemaResume=true.
- Fix: the OptiX temporal models read the normal guide in CAMERA space (optix_host.h); cinema passed world normals.
  NativeDenoise.cameraSpace (x right, y up, z toward the camera) now feeds both the temporal denoiser and the dumps.
- Promo tools (work/promo): PromoQa (-Dspectralgi.qaPromo=<shots file> -Dspectralgi.qaDir=<dir>, game copy only: per shot
  vanilla screenshot "-off" via SpectralClient.setEnabled(false), real-time "-rt", snapshot; "video..." shots record a
  cinema base), PromoRender.java (photo via RenderQueue.renderPhoto), PromoVideo.java (Cinema.render with a track),
  CinemaUpscale.java (.aov -> 2x PNGs at the median exposure), Composite.java (RTX OFF / ON split), pngs2mp4.exe
  (Media Foundation H.264, MinGW -municode; no ffmpeg on this machine), render-photos.ps1, render-video.ps1.- Water dispersion under water (finding, 00:10-00:35): with waterDispersion every caustic path through the wavy surface
  becomes single-wavelength (x4 on one hero wavelength): an under-water view (atrium pool, noon, 320x180, 45 s) had
  est. relMSE .2247 with it and .0264 without it (8.5x); 18 min at 1280x720: .146 (saturated single-pixel dots all over,
  OIDN keeps them) vs .0163 (clean). Tried and reverted: volume merging for water seen straight by an under-water camera
  (instead of light tracing + MIS): all tiles went PT, relMSE .31, dots unchanged (they are not light-tracing splats).
  Promo under-water shot and the video use waterDispersion=false (water absorption stays spectral). Candidate fix for
  later: split photons / camera paths at a dispersive delta interface into the hero wavelengths (no x4 collapse).
- Video post-process (work/promo/CinemaUpscale.java): mode oidnup (default) = OIDN per frame, then the OptiX temporal 2x
  upscaler (clean and stable: the raw-frame upscaler keeps residual grain and glass-dispersion dots as "detail", red /
  green dots on the stained glass); mode up = upscaler on the raw frame (sharper). -Dclamp=k (default 4) scales isolated
  peaks (> k x the brightest of the 8 neighbours) before denoising (~100 pixels per 1280x800 frame at 75 s).- Video (done 05:24): work/promo/video, recording rec-overview + track.txt, 193 frames 1280x800 at 75 s (Adaptive warm
  start, settings-nowd.job), CinemaUpscale oidnup -> frames-2x (2560x1600, 56 s), pngs2mp4 24 fps 40 Mbps ->
  final/atrium-orbit-2560x1600.mp4 (+ -sharp.mp4 = raw-frame upscaler). Re-deciding frames (every 24th, warm mode 2)
  restart from all-bidirectional tiles and converge within the frame (~3000 -> 100-400 bidirectional of 4000); their
  noise proxy is +1..7% (FrameNoise.java). Starting mode 2 from the previous map (checkerboard measuring only) was tried
  (test-n12): WarmTest inconclusive, the following frame 10% worse in MAPE -> reverted.
- Open: the k rule is discontinuous at 10% bidirectional tiles (>= 10%: balanced against the median bidirectional tile,
  k ~1.45; < 10%: mean 3 among PT tiles) - decisions near 10% flip every PT tile between k ~3 and ~1.45.
- Deployed 05:33: test-n13 (= n11 behaviour, comments only), SHA-256 7FFACF3679A7F38A..., OpticsCheck PASS.
### 2026-11-28: wavelength splitting, reciprocal water interface, Adaptive v3, review-4 fixes (backup: work/backup-before-split-1128)
- Wavelength splitting (offline.cuh bandOnly / laneWavelength, bdpt.cuh SplitStack, OFF.waveSplit, env SPECTRALGI_WAVE_SPLIT=0
  = old collapse): a dispersive refraction of a 4-wavelength packet makes 4 single-wavelength branches (band 1..4, other
  channels zero, weight (1-F_i)/(1-F_hero), no x4). Each branch is evaluated at its next scattering vertex (photon stored,
  NEE, merging), then ONE chosen uniformly goes on x NW (fresh=2; the others stop, fresh=1). Rules (measured, see below):
  camera paths entering a medium before any scattering vertex collapse to the hero (pdf form, terminateSecondary - the old
  behaviour; splitting there x4'd every pixel behind a pool surface); light paths split only into the camera's own medium
  (sameMedium(next, cameraMediumOf())), else collapse. Photons are chained per lane in the grids (cellHash(..., v.band),
  laneOf / laneMeets); merges and connections skip lane-mismatched pairs. Branch stacks are compact (one float throughput);
  run-time lane indexing is a select chain (laneWavelength): w.l[lane] put the path state in local memory (PT -24%).
  Twin test (work/diag/TwinTest.java: two seeds, E[(X1-X2)^2]/2, reference-free; SplitTest pool, 15 s, consistent Adaptive):
  under water + water dispersion .00021 (old) -> .00005 (= without dispersion .00003); above water + dispersion .00033 ->
  .00037 (within the twin noise); no dispersion unchanged. Speed vs n13 (no dispersion): PT -2%, BDPT -2%, VCM -5%.
- Water interface, reciprocal (offline.cuh interfaceSpectralN / InterfaceSide, review 4 #1): the wave normal Ns is used when the
  incoming direction meets it head-on (dot < -1e-3), else the face; an event is taken only if its reverse makes the same
  choice (reverseAdmissible, using ns(-face) = -ns: one waterNormal evaluation), else absorbed. The old fallback was not
  reciprocal (low sun: 31% transmission one way, TIR the other).
- PT caustic MIS (review #2): PATH_MCAM vcDVC gets |cos out|/|cos in| at reflections too (dvc lambda).
- Adaptive v3 (offline.cu tilePT / accumulate / tileFold / tileStats, host.cpp adaptiveIteration / adaptiveDecide):
  every pixel gets ONE estimate per image iteration (PT tiles: the mean of their k samples) -> the image is the plain mean of
  conditionally unbiased iteration estimates: unbiased for a fixed number of image iterations whatever modes / k / guides were
  chosen from earlier samples (review #3; per-sample averaging let in-sum samples change later counts). sumSq is per
  iteration, so the noise metrics include the within-iteration correlations (shared wavelengths, photons, splats; review #4).
  candStats stride 6 (PT: iteration-mean moments, max, within-iteration SS and dof), tileMoments (per tile+mode: per-iteration
  tile means -> moments; z-test standard errors include pixel correlations), tileStats stride 16. Decisions: joint
  allocation minimising (sum R_t)(fixed + sum c_t): each tile takes the option with the smaller R_t/R + c_t/C, PT samples
  k = sqrt(V_e C / (R c_sample)) with V_e the per-sample (within) part and V_Z the shared part of the iteration variance,
  1..8 (ADAPT_MAX_K), +-0.5 hysteresis; one rule for any tile mix (the 10% discontinuity is gone). PT measuring uses k=2;
  cPT is the camera cost per sample (the caustic light pass is a per-tile fixed cost); cOverhead = wall - GPU per iteration.
  Pool under water (AdaptiveTest, 15 s): v3 chose k=1 everywhere (shared variance dominates), 4.2x the iterations of v2.
  Diagnostics: SPECTRALGI_ADAPT_DIAG 1 = no directional guides, 2 = no sun-disc guiding.
- Scene bounds from the quads (host.cpp prepareOffline): GPU light-path discs used 16^3 section boxes; geometry outside its box
  (the entity section; test quads) was outside the disc's reach and a low sun's disc cut through a pool: light paths started
  under water in air state (light tracing alone 3.9x red; guided bidirectional Adaptive tiles 1.69x red at 3.4 deg sun).
  Pre-existing (n13 had it). Fixed: Adaptive .993/.998/1.000 of PT there; SplitTest -Dwalls=true (closed pool), -DsunElev.
- Checkpoint (review #5): resumed Adaptive continues the merging radius schedule (vcmIterations = resumed iteration);
  CPU passes continue at the saved count (checkpoint v2 stores it; v1: the GPU pass count) - new seeds, radius schedule goes on
  (JNI offlineCpuResume). CheckpointTest: resumed at 165, finished 300, checkpoint removed.
- Reservoirs (LocalVertices / SplatList) choose by a per-reservoir salt from the owner's random stream (MLT: primary samples),
  not by hashing the item.
- LabPBR: predefined metals 230..237 are tinted by the albedo (standard); PbrAtlas gives vanilla metals 255 (albedo as F0) so
  their colour is not applied twice (iron/gold/copper now textured reflections, real time too).
- Java: import ids file-safe (RenderQueue.safeId, no '.': ".." escaped imported/), photo ids unique within a second
  (PhotoMode TAKEN + uniqueId), the job editor edits a copy and writes back only while the job is not rendering, renders use
  a settings copy, temporal denoiser on a still = OIDN, cinema without PNG writes frame-N-denoised.exr, keyframe yaw unwrapped,
  a 1-key track spans the recording, old job files without `mode` stay manual (no PATH -> Adaptive migration).
- Not changed (documented): BOTH-device MLT variance composition (pseudo-moments of GPU groups and CPU chains are added),
  MNEE tail roulette q=.95 (infinite second moment when the root's basin is < 5%; MNEE is off by default and not used by
  Adaptive), real-time walk-queue overflow (frame), entity object motion vectors, entity texture cache invalidation, recording
  updates outside the real-time residency (Scene RADIUS 5, max 12, also capped by the game's render distance).
- Promo 2 (work/promo2): PromoQa scout mode (-Dspectralgi.qaPromoScout=true: rt screenshots only), /locate via chat log;
  coast world copy (work/qa-review3/game, renderDistance 14 there); landscapes need -Dspectralgi.radius=12 and the render
  distance (snapshot = resident sections). SunDir.java prints a snapshot's sun direction.- Deployed 2026-11-28 11:10: SHA-256 7413F4D76A90F46F... (build/libs = mods = work/diag/test-final.jar), OpticsCheck PASS,
  Review3Test BDPT/VCM/MLT within 0.5% of PT, CheckpointTest pass. Previous: work/diag/test-n13.jar.
- Promo 2 stills (work/promo2, render-all.ps1, 1280x720 x 18 min, the user's 113400 job settings incl. water dispersion):
  coast-113400 (old capture), cherry-grove (1275.5 95 450.5, yaw 180, t 11600), forest-lake (988.5 116 835.5, yaw 270,
  pitch 18, t 10600), aquarium-cat (beach islet at 1946..1949 x 1236..1239, cat in the tank's caustics, t 9000),
  lantern-cellar (closed deepslate room at 2000..2012 160..168 1200..1212, fog .025 g .7, shown at 0.5x the metered
  exposure). PromoQa tp sets the FEET: the eye is 1.62 higher.
- Glass material (user request, 2026-11-28 afternoon): glass, glass panes and the stained panes' edge strips no longer
  turn vanilla's opaque frame/streak texels (alpha 255; glass 65 texels, pane tops 32) into an opaque white film
  (scene.cuh unpack: coverage only for TINTED_GLASS, optics.cuh). Stained glass never had film texels (alpha <= 163).
  Real time and offline alike; OpticsCheck PASS. Jar SHA-256 AA96472AC8A7741B... (mods, QA copy, work/diag/test-glass.jar).
- Aquarium v2 (shots-aqua4.txt, capture10): 6x4 ring of glass panes (explicit connection states: /fill does not
  connect a pane to blocks placed before it) on the beach at 1945..1950 x 1236..1239, water 2 deep, panes to the
  water line; cat and axolotl face each other through the east glass; t 7400; final at 1.4x the metered exposure.
  Waterless half-block gap between a pane (block centre) and the water is inherent (waterlogged panes put water
  outside the glass). /kill of a cat drops string: kill @e[type=item] after it.

### 2026-11-29: Adaptive v4 (offline), ReSTIR DI and the DLSS tear (real time) - backup work/backup-before-adaptive2-1128
- Where the offline error comes from (work/adaptive2: run.ps1 + runs*.txt -> results*.txt; PromoRender, 640x360, 60 s, the
  user's job settings): fogged cellar relMSE .065 vs .023 without fog; coast .093 vs .025 without water dispersion; light paths
  x2 coast .093 -> .062 / lake .0155 -> .0109 by relMSE but only -8% / -3% by MAPE (in sunlit water scenes relMSE is held by a
  few heavy-tail pixels: +-30% between configurations is that lottery - compare MAPE there); measuring iterations 2.5-5% of
  GPU time. Seeds: job `seed` reaches the GPU; two seeds of the cellar agree within 1%.
- Equiangular lamp sampling (offline.cuh equiCamera, flightPdf, fogDepth, Equi*, misWeight3, PATH_EQUI): the CAMERA segment
  only, before the path loop (its own closest-hit trace), where lamps can dominate the medium: height fog, water, haze when
  the key light is not the sun. Three-way power heuristic per scattering component (medium / fog) against free flight +
  light sampling and free flight + phase sampling (a lamp hit right after the camera segment's medium vertex: PATH_EQUI and
  its free-flight density eqPd). A per-segment version doubled the cost per sample and slowed PT 21% even when off
  (register pressure, PathState fields) - removed. Cellar 60 s relMSE .101 -> .069 / .100 -> .065 (two seeds), MAPE
  -27/-28%; 240 s .025 -> .018; bias (RegionRatio.java, 240 s each): image 1.0002/0.9998/1.0000, 4x4 regions within
  +-0.6%. Daylight scenes unchanged (cherry .00628 / .00611). Review3Test (under-water lamp) PT = BDPT within 0.2%.
  SPECTRALGI_EQUI=0 turns it off. CPU workers run the same code.
- Light paths per pass in the joint allocation (adaptiveDecide; PtCaustics::note -> OfflineParams.photonStats -> tileStats[15]):
  A = N x per-iteration variance of the photon estimators' share (relative, per tile); minimise (R_rest + A/N)(C_rest + c N)
  with N >= the old per-pixel rule (never fewer), <= 1M. On lake / coast the photon share was 2-5% of the path tracer's
  variance, so N stays at the floor there. SPECTRALGI_LIGHT_FIXED=1 old rule, SPECTRALGI_LIGHT_SCALE (tests),
  SPECTRALGI_ADAPT_DEBUG prints the model. render.txt adaptive= now also gives the GPU ms per image iteration (light pass /
  PT / bidirectional), host ms, the measuring share and the light paths.
- ReSTIR DI, real time (flag 256; SpectralClient.restir, default on: -Dspectralgi.restir=false or restir=false in
  config/spectralgi.properties; never in the reference mode): pathtrace.cu restirCamera draws 4 candidates from the
  primary surface's light-cell slots (target = unshadowed contribution, AREA measure), reuses the reprojected surface's
  reservoir of the previous frame (M cap 20 x 4, unbiased 1/Z with restirDomain), and the walk shades the survivor with the
  vertex's one shadow ray (Shadow.owned: no MIS; BSDF hits of slot lamps from that vertex weight 0 via restirPrev). Reservoir
  = lamp index + emitterPoint numbers + W, M, target; restirPrevOk resets when the emitter table is rebuilt. RestirCheck.java
  (work/diag; SPECTRALGI_READ_SAMPLE=1 makes readLinear return each frame's raw radiance): per-frame L1 vs a 2000-frame
  reference, RIS .479 -> .358 (32 lamps + walls), .402 -> .294 (open), means 0.999-1.000. Spatial reuse (test mode 16,
  __raygen__restir) was worse in both (.392 / .330, also with the temporal input taken before it); visibility reuse (1|2)
  darkened 5-12%: both off. SPECTRALGI_RESTIR_MODE / _CAND / _NEIGH / _RADIUS / _CAP for tests. Cost at 853x533: camera
  +0.47 ms, walk -0.22 ms (optix p50 8.08 vs 8.13). In game (night hall, QA copy) the pictures match.
- DLSS tear ("画面抖动"): NGX's CUDA evaluation was not ordered with our non-blocking stream, so the display pass read the
  output half-written. Pan test (Benchmark -Dspectralgi.qaPan=12 -Dspectralgi.qaBurst=40 at the gallery; FrameJitter.java
  -Dbands=8 <dir> 0 0 1 1): one image half unchanged from the previous frame in 6/39 frames (Ultra Performance), 3/39
  (Performance), 0/39 with the OptiX denoiser; with an event recorded on CU_STREAM_LEGACY after the evaluation and waited on
  by our stream: 0/39 and 0/79 (SPECTRALGI_NGX_SYNC 0 none / 1 this / 2 cuCtxSynchronize). Still views: shift < 0.03 px.
- QA: Benchmark -Dspectralgi.qaBurst=N saves the last N frames (burst-NNN.png); qaPan turns with changeLookDirection (yaw
  and prevYaw: setYaw alone made the camera jump at ticks) in fixed 1/60 s steps while bursting. PromoQa night hall:
  work/adaptive2/shots-hall.txt (coast copy, 2098..2126 x 158..170 x 1298..1326, 25 torches, 9 lanterns, campfire).
- Screen flicker outside the game (system, not this code): no display-driver TDR events; panel BOE NE160QD2-MZ2 2560x1600
  300 Hz on the NVIDIA GPU and enumerated through both GPUs (Advanced Optimus), Armoury Crate running. Kernel-Power 41
  twice on 11-28 (sleep in progress, bug check 0).
- Open: red speckles on a dark carpet appeared in one of two identical captures (either ReSTIR setting, not investigated);
  ReSTIR GI not implemented; the real-time Adaptive preset controller is unchanged (ReSTIR is on in every rung).
- Deployed 2026-11-29: SHA-256 7DB10C9D25AEAB5F... (build/libs = mods = QA copy = work/diag/test-v4.jar), OpticsCheck PASS,
  Review3Test within 0.5%, CheckpointTest pass (fogged cellar, resumed at 134 and 290, finished 4000).
### 2026-11-29 (afternoon): ReSTIR GI (real time), offline water/glass tails - backup work/backup-before-restirgi-1129
- ReSTIR GI (pathtrace.cu, flag 512, SpectralClient.restirGi / config restirGi, default on; never in the reference mode, needs GI
  and bounces >= 2): the light the primary surface x1 gets from the DIFFUSE LOBE of the surface x2 its BSDF continuation hits
  straight (no interface, no medium vertex, x2 plain opaque, no shading-normal fallback at x2) is resampled. The walk routes that
  light (x2's light sample, caustic photons, and everything later times x2's diffuse share giShare) into Dt = outgoing radiance /
  coupling(ns2.wo2) instead of the pixel (giLo; giRouted keeps it for the cache's training targets) and writes the candidate
  (W = 1 / (pdf_bsdf(x1) x survival x cos2/d^2 x no-scatter probability)); __raygen__restirGi (after the walk) combines it with
  previous-frame reservoirs (reprojected pixel + giNeighbours random similar pixels within giRadius) by pairwise MIS (GRIS) with
  confidences (cap 20), targets include the visibility of x2 from each x1 (occlusion rays, one trace site), and shades the survivor
  into accum (classic path: demodulated diffuse share into accumDiffuse). Exact reconnection: area measure (Jacobian 1), the
  Ashikhmin-Shirley diffuse lobe depends on wo only through coupling(n.wo). ReservoirGI 64 B (Dt + M as halves, x1 BSDF as 8-bit
  values; the stored target is computed with that quantized BSDF so every input's MIS uses one target function).
  GiCheck.java (work/diag, SPECTRALGI_READ_SAMPLE=1, per-frame relative L1 of the raw radiance vs a 4000-6000 frame reference):
  room lit through a ceiling opening 1.12 no GI reuse / .82 temporal / .51 + 1 neighbour (default) / .45 + 2 / .43 + 3 / .40 + 4;
  open sunlit floor .159 / .137 / .140; lamps behind an alcove 1.21 / .92 (+1); with the neural cache (-Dnrc=true) .94 / .49;
  means within .1-.4% of the baseline everywhere. The 1/Z normalisation (first version) was unbiased in theory but gave outliers
  with spatial reuse (+7.6% in a region of the open scene, -0.7..-2% in the room): pairwise MIS fixed it.
  GPU (gallery, 853x533 -> 2560x1600): GI pass .38 ms without reuse, .89 temporal, 1.28 + 1 neighbour, 1.70 + 2, 2.18 + 3; walk
  +.1 ms. Tests: SPECTRALGI_GI_MODE (1 temporal, 2 spatial, 3 both), _NEIGH, _RADIUS, _CAP.
- Offline, where the error of water / glass scenes is (work/adaptive3, run.ps1 + runs*.txt -> results*.txt; reference-free twin
  error: work/diag/TwinExr.java <w> <h> a.exr b.exr, two seeds, -Dmap= / -Dtop= heat maps and worst pixels): coast (camera above
  water) twin relMSE .119 with water dispersion vs .037 without, almost all in red (single-wavelength paths after a dispersive
  interface: their RGB weights do not cancel; per-sample red variance of water light ~200x a packet's for any wavelength pdf
  tried); splitting everywhere (SPECTRALGI_WAVE_SPLIT=2: camera and light paths into any medium) .116 - no gain, the deep part of
  every path is single-wavelength either way. Aquarium: glass dispersion .0036 vs .0015 without. Keeping lanes correlated (CRN
  lanes, reconnection) would cost ~4x the path tracing: not done.
- Heavy tails: aquarium top 0.1% pixels hold ~30% of the error (sea-reflected sun on sand and hills merged through a 5 cm disc far
  smaller than a distant pixel); coast deep water: volume merging too noisy at its radius. Bisection (SPECTRALGI_PTC_OFF): surface
  merging off 3.7x worse, light tracing / volume merging off no gain in the aquarium, connections off -17% there.
  Fixes: (1) PT-tile surface merging widens its radius to the pixel footprint at the camera's first scattering vertex
  (PtCaustics::radiusAt: 2 pixels at the travelled distance, between the iteration radius and 4x it; connect() uses the same
  radius for its MIS partner) through a second, coarse caustic grid (causticHead2 / causticNext2, cell 8 radius);
  SPECTRALGI_FOOTPRINT=0 off. (2) Volume merging radius 6x the merge radius (was 3x): coast .0365 / .0273 (4) / .0213 (6) / .0161
  (12), regional means within the seed-to-seed noise; 12 not taken (radius shrinks only as i^((alpha-1)/3): long blur of shafts).
  A global 4x merge radius instead made the aquarium 5.7x worse (Adaptive moved tiles to VCM).
  Results (60 s, 640x360, the user's job settings, twin relMSE / MAPE): coast .119 / .169 -> .062 / .116, aquarium .0045 / .028 ->
  .0032 / .025, lake .018 / .046 -> .015 / .039, cherry .0062 -> .0064 (noise), cellar .109 -> .108.
  Caution: at 60 s the twin error hides rare heavy samples that have not happened yet (volume merging off looked 28% better on
  the coast, but its tail share doubled - the 11-27 rise after 90 s); compare tail shares too.
- Manifold sampling is never used by Adaptive (host offlineBegin: integrator 7 -> manifold 0, GPU tiles and CPU workers): the
  photon estimators / BPT own those paths and MNEE's regional bias (11-27) is unexplained. PATH / BRANCHED keep it as an opt-in.
- ReSTIR GI in the game (night hall, QA copy, DLSS): repeated captures are ~7% brighter (sRGB mean) with GI than without, the
  shadowed floor +2..+4.5 levels, repeats of one setting within .5. Not a GI bias: work/diag/RtSnapshot.java (a captured .sgscene
  in the REAL-TIME renderer, headless, raw per-frame radiance) gives on the same hall GI off .9997 / on 1.0003 of a 3000-frame
  reference (regions within 1%), with the neural cache .9993 / 1.0005; per-frame L1 .227 -> .195 (cache .202 -> .184). The
  difference is the reconstruction: the spiky input without GI loses more energy (finish-pass clamp at 64 / exposure, RR's
  outlier handling). Cache training targets add back the light routed to the GI sample (giRouted; cold-start training paths).
- Tests 2026-11-29 13:00: OpticsCheck PASS; Review3Test BDPT/VCM/MLT within .5% of PT; CheckpointTest (Adaptive, fogged cellar)
  resumed at 134 and 286, finished 4000, checkpoint removed; SplitTest (Adaptive vs plain PT, pools above / under water /
  under water + dispersion) 1.002-1.003 / 1.001-1.004 / 1.005-1.020 with the PT reference's own error .8-1.8%.
- Deployed 2026-11-29 13:11: SHA-256 070E39526797F6B8... (build/libs = .minecraft/mods = QA copy = work/diag/test-gi.jar).
  Previous: work/diag/test-v4.jar.
- Open: dispersion's single-wavelength colour noise (needs lanes kept on correlated paths: ~4x path cost, not done); the 0.1%
  tail of the aquarium (~30% of its error) remains; volume merging vs path tracing in deep wavy water is scene dependent (only
  the radius was changed); ReSTIR GI costs ~1.4 ms at 853x533 (+10%).

### 2026-11-29 (evening): dispersion investigation (offline)
- Where the cost of dispersion is (work/adaptive3 batches 8-12, twin relMSE, 60 s, 640x360, the user's settings; diagnostics
  SPECTRALGI_DISP_DIAG, biased, tests only: 1 camera paths / 2 light paths non-dispersive, 4 camera only its first refraction,
  8 camera chain before its first scattering vertex non-dispersive): coast collapse .062, no water dispersion .018; camera
  non-dispersive .061, light non-dispersive .058 - one side alone changes nothing: a merge is single-wavelength whenever
  either end is. Aquarium collapse .0032, no dispersion .0012, camera non-dispersive .0021 (camera side dominates there),
  light non-dispersive .0030.
- Tried (exact): splitting everywhere (SPECTRALGI_WAVE_SPLIT=2) coast .065 / aquarium .0038-.0043: per-iteration variance 2.4x
  lower than the collapse but each PT sample costs 2.24x (.233 vs .104 ms: three branches evaluate their first vertex fully);
  common random numbers for the branches of a split (bdpt.cuh rngSave / rngRestore, SplitStack keeps the state, offline.cuh
  PathState.crn; OfflineParams.waveCrn, SPECTRALGI_WAVE_CRN=0 off) - no measurable gain (the deep part of every path stays
  single-wavelength); branches that end at their first vertex merge without medium-photon connections (OfflineParams.laneCheap,
  SPECTRALGI_LANE_CHEAP=0 off; merging alone is consistent for those paths): .233 -> .178 ms per sample, coast .059, aquarium
  .0036 (split) - still about the collapse. Both kept as defaults (pool tests: under water .00312 vs .00306, above .0097 vs
  .0122; Adaptive means unchanged within .4%).
- Bounds for the real fix, camera-chain reconnection (every wavelength's camera ray solved to reach the hero's first vertex:
  shared merges / light samples and a 4-wavelength continuation; Newton on the film position through the recorded interfaces,
  validation rays, film-space splats with the density of the hero samples, MIS with plain splitting for coverage at the
  filter edge, image border and bidirectional tiles): diagnostic upper bound (camera non-dispersive everywhere + split light
  paths) coast .026 / aquarium .0016; realistic (camera entry chain only, diag 8 + split elsewhere) coast .035 / aquarium
  .0024 at .15 ms per sample, before the solver / splat overhead -> expected ~1.3-1.4x on water seen from above, ~1.1x on the
  aquarium. Not implemented. Lane shifts on the film are 1-4 px at 640x360 for deep water (pixel-local reconnection would lose
  most lanes); through glass panes ~0.1 px (a slab-only, pixel-local version is the cheap special case).
- Denoised (OIDN) coast at 60 s: with and without water dispersion look the same apart from a few red dots.
- Deployed 2026-11-29 evening: SHA-256 CC10E3A71916D3A4... (build/libs = .minecraft/mods = QA copy = work/diag/test-disp.jar),
  OpticsCheck PASS, Review3Test within .5%.

### 2026-12-03: pre-release v0.1 (deployed C0DA8D03E1DC0844 = build/libs = mods = work/diag/test-v01.jar; previous jar backed up as work/diag/test-disp-deployed-backup.jar)
- DLSS wobble fixed (host.cpp ngxInputs): NGX evaluates on the legacy stream, which did not wait for our non-blocking stream
  -> it read this frame's inputs half-written. Game walls 0.99 -> 0.001 px shift, water 1.01 -> 0.04 px (SPECTRALGI_NGX_PRE=0
  old). Costs ~0.5 ms (NGX can no longer start early). Test switches: SPECTRALGI_RR_PRESET D/E, SPECTRALGI_JITTER_FLIP,
  SPECTRALGI_DLSS_LOG. QA burst frames are now kept in memory (no 500 ms PNG stalls). Tools: work/diag RtDlss (-Dtimestep,
  -Dburst, -Dsky), RtTime, RtStill, PairCrop, QuadKinds.
- Walk compiled twice (__raygen__walk / __raygen__walkGi, walk<GI_WALK>): GI bookkeeping cost 0.8 ms with GI off. GI state
  partly in the candidate record (giScratch*). GiCheck means unchanged.
- First-person body no longer in the light scene (its shadow was the "black" patch); selfShadow=true keeps it.
- Foliage light model (scene.cuh foliageTested, FOLIAGE bit 8 on kind-4 leaf quads from Materials): light rays test ONE face
  per leaf block (direction-independent choice: symmetric); VIS_LOOK rays (camera chain, connections to the camera; offline
  State.look / closest(...,look)) see leaves as drawn. Shadow under canopies +9..12%, many more sun flecks; +4% GPU in a
  leaf-heavy view; offline GPU PT = BDPT = CPU PT (1.000). SPECTRALGI_FOLIAGE=0 old model. ALWAYS check build exit codes:
  a failed native build silently kept the previous DLL for several test rounds.
- Shader packs (ShaderPack.java, ShaderPost.java, MoreScreen, F7 row): OptiFine/Iris composite+final rewritten to core GLSL;
  the tail of passes that read only colortex0 / their own outputs / depth / noise / custom textures runs (lighting, GI,
  shadow-map and G-buffer passes are left out, decided from the linked programs' active samplers). Offline: final-post.png
  (tail without depth readers) via RenderQueue.postHook. Test packs: work/shaderpacks (Classic, PTGI zip, Core) - all three
  work in the QA copy. Real packs (BSL, Complementary, SEUS PTGI) NOT tested yet (no download permission asked yet).
- Shader pack details: ShaderPack.active() evaluates the pack's #if logic (option defaults, stage defines; commented-out code
  ignored) so the live DRAWBUFFERS / RENDERTARGETS directive and the live code count. The frame goes into the colortex that
  lets the longest tail run (BSL 0, Complementary 3). Input encoding from the tail's live code: a tonemap -> scene-referred HDR
  (inverse of our ACES fit), only a gamma encode -> display-linear, neither -> display-encoded (after the pack's tonemap).
  gl_Fog -> struct uniform sgi_Fog. Offline tail: same dependency rule without depth readers, its own frame buffer
  (BSL: final on colortex1); its GL transfers unbind pixel pack/unpack buffers (a bound one killed the game silently).
  The log lists every program's writes / reads and the offline tail. Real packs (Modrinth, SHA-512 checked, work/packs-dl):
  BSL v10.1.8 runs composite4..final (bloom, lens flare, FXAA, TAA, grade; its lighting passes read colortex1 normals and
  are left out); Complementary Reimagined r5.10 runs only final (its bloom / tonemap / TAA read the colortex6 material mask).
  QA: work/stability runs14-16 (pack-*), title-screen queue with a pack writes final-post.png (queue-post3.log).
- Tests 2026-12-03: OpticsCheck PASS; Review3Test BDPT/VCM/MLT within .5% of PT; CheckpointTest (Adaptive cellar) resumed at
  132 and 280, finished 4000, checkpoint removed; QA suite (copy, 2560x1600) all 8 views OK (work/stability/suite-v01).
- Not done: offline wavelength reconnection. Exact version needs a random hero lane per sample (lane 0 is the hero
  throughout offline.cuh / bdpt.cuh and the per-lane photon chains), MIS over the 4 possible heroes (covers image borders and
  bidirectional tiles without margins), per-lane wo shading at the first vertex, per-lane SP accumulation, splats folded into
  Adaptive's per-iteration estimates. Expected 1.2-1.4x only on water seen from above with water dispersion on.
### 2026-12-03/04: human eye model, NRC / DLSS units, leaves, reflections (source after the eye work = work/backup-before-reconnect-1204, with its jar)
- REMOVED 2026-12-04 (user: a real eye model makes the game look strange; wanted a rough post-process look instead) -
  replaced by the "light look" (see the 2026-12-04 (night) section). Kept from this work: NRC in display units, DLSS
  pre-exposure, premultiplied composite. What the removed eye model was:
- Eye model (real time default on: CameraFrame.eyeModel, F7 More screen, -Dspectralgi.eyeModel; offline: OfflineSettings.eye,
  default OFF = physical pixels, PNG only, EXR always radiance; NativeBridge.eyeImage CPU, steady state for stills, state
  carried across cinema frames). Transport: camera[C_AMBIENT=28] < 0 (no ambient floor then). optics.cuh eyeUpdate /
  eyeDisplayLinear: 1 radiance unit = 8333 cd/m^2; display observer adapted to 25 cd/m^2, white 100. Cones: Hunt sigma as
  in Pattanaik et al. 2000 (formula verified from the paper), soft cap of the adapted mean at EYE_MEAN_CAP .45. Rods:
  Ferwerda et al. 1996 rod TVI threshold matching (constants from memory, continuity-checked, not re-read). Pigment
  bleaching (Rushton/Hunt: Gh 2e6 / .04, tau 110 / 400 s), neural t0 80 / 150 ms, CIE 23539 mesopic share, Larson scotopic
  luminance, Thompson night tint. Glare: CIE 135/1999 general disability glare PSF (age 25, p .5; from memory) on the
  excess above display white (9-level pyramid, annulus weights) + analytic sun / moon veil (12 visibility rays,
  __raygen__eyeKey). Physical night with the eye: moon .25 lx, night sky x6e-6, twilight floor by sun elevation.
  Composite is premultiplied (ONE, ONE_MINUS_SRC_ALPHA); vanilla sky modulated by day only. EXPOSURE_SLOTS = bins + 4.
- A sealed room was NOT black: two sources, both found with SPECTRALGI_EYE_LOG=1 (eye state every 60 frames) and
  work/eye/DarkProbe.java (headless real-time probe of a snapshot: 100% zero pixels there):
  (1) the neural radiance cache: its relative loss floor (.01) sat far above night radiance (~1e-6), so it predicted
  moonlight in unlit rooms. Now trained / queried in display units (x displayScale = the frame's exposure; nrcTrain /
  nrcInfer take `scale`). (2) DLSS: half precision inside; night radiance was subnormal there with a floor ~1.5e-7
  (exactly histogram bin 40). The DLSS colour is now pre-exposed (Params.dlssPreExposure = displayScale, Finish and
  nrcInfer write x K, NGX InPreExposure = K, display divides by K: the output IS in the pre-exposed space - noon image
  identical, mean 150.1 vs 150.2). Night under DLSS is no longer crushed (moonlit lake 3x brighter, i.e. as raw).
- QA shots: work/eye/shots-eye2.txt (night, torch hall, sealed box, cave opening at noon, sunrise, noon; coast copy;
  fills need the area loaded: keep box shots right after the hall). Box mean 0.0, cave opening blows out with glare,
  hall torches glare, night starts dark-adapting (rods bleached by the daytime title load recover with tau 400 s).
### 2026-12-04: offline wavelength reconnection, Adaptive statistics and guard fixes (source before: work/backup-before-reconnect-1204)
- Camera-chain wavelength reconnection (native/recon.cuh, estimator at the top of the file; OfflineParams.reconnect): Adaptive
  PT tiles with water dispersion (waveSplit 1). A camera ray that refracts into water before its first scattering vertex x1
  keeps all four wavelengths: every other lane is solved to the same x1 through its own wave-surface point (Newton in
  camera-relative coordinates: world floats ~1e3 blocks out missed the tolerance in a third of the samples), closure test (all
  12 directed solves find the same 4 roots, else the old collapse), balance MIS over the hero choices with the PT film density q
  (k samples x pixel filter), lanes splatted at their own film points (reconImage: two parity images; __raygen__reconFold adds
  them to the pixels' iteration estimates), visibility camera -> s_k -> x1 after the sample (reconValidate, Zp / Z rescale). The
  path carries beta x q0 (hero film density, removed in reconValidate): with 1 / q0 in it, k samples per pixel had k times the
  roulette kills. While it is on, light paths split at every dispersive refraction (bdpt.cuh). Default on;
  SPECTRALGI_RECONNECT=0 off. Not for glass, the CPU workers, PATH / BRANCHED.
- Gate: after 4 PT samples per pixel a job with < 0.5% reconnected samples turns it off (__raygen__tilePTRecon costs ~13% per
  sample even with nothing to reconnect: fogged cellar); render.txt adaptive= says on/off and the share. Per-tile gating
  exists as an opt-in (SPECTRALGI_RECON_TILE=<share of a tile's samples>, tileRecon / reconPixel: the film-density domain is
  then the reconnecting tiles, exact like the image border) but loses: the extra launches over few tiles run the GPU half empty
  (lake, 130 of 920 tiles: 0.129 vs 0.123 us per sample, same error).
- PT tiles launch once per sample index (tiles sorted by k, OfflineParams.ptSample, running sums in ptScratch, 4 F4 per pixel:
  samples, first sample / even own sums, deviations / odd own sums, photon RGB). All k samples in one thread's loop left the
  reconnection block with few active lanes (coast: x1.53 per sample at k = 2, x1.95 at k = 4); it is also faster without it
  (cherry grove: 70 vs 88-98 ms per image iteration at k ~3).
- Adaptive statistics are colour-aware like the queue's metrics: candStats stride 8 (CS_R/G/B sums, CS_Q = sum_c Y_c c^2, CS_N,
  CS_MAX, CS_W within-iteration SS (PT) / caustic light (BD), CS_DOF); tileStats error = sum_c Y_c Var_c around per-channel
  pooled references (luminance variance hid dispersion colour noise: free k was 3-5 on the coast, where 1 is best). photonStats
  RGB (PHOTON_STATS 9): a luminance photon variance against the colour-aware rest gave the aquarium half the light paths (-15%).
  With reconnection, the within variance comes from even / odd half-estimates (splats made the per-sample spread overstate it).
- Darkness guard: "PT darker than the bidirectional mode by z > 3 and > 5%" no longer disqualifies PT tiles that merge caustic
  photons (consistent setting). 240 s forced PT / BPT / VCM references (cherry grove, aquarium; TileMean.java) put the truth at
  the PT tile mean in all 8 tiles it had flagged; VCM itself was up to +33% (aquarium tile 523: sea-reflected sun on distant
  grass); every flag left one bidirectional tile paying a full VCM light pass per iteration (-5% image quality). The unbiased
  setting (BPT tiles) and the "BD darker" test are unchanged.
- Diagnostics: SPECTRALGI_RECONNECT bits (biased) 2 no closure test, 4 no visibility, 16 hero direction for every lane, 32 no
  splats; (exact, cost tests) 8 no extra light splitting, 64 never reconnect, 128 solve then collapse. SPECTRALGI_RECON_STATS=1
  counters every 64 iterations. SPECTRALGI_ADAPT_DEBUG: per-iteration costs (reconnection tiles separately), the variance and
  light-path models, and why each remaining bidirectional tile is bidirectional (up to 8). SPECTRALGI_ADAPT_KMAX /
  SPECTRALGI_ADAPT_KFORCE (with adaptiveForce) fix k.
- Results (60 s, 640x360, the user's job settings, two seeds; twin relMSE / clamped / MAPE), v0.1 jar -> this build: coast
  .062 / .034 / .116 -> .020 / .017 / .079; lake .0154 / .0076 / .039 -> .0054 / .0050 / .035; fogged cellar .108 / .094 / .183
  -> .051 / .048 / .126 (no reconnection there: per-sample launches, statistics); cherry grove .0058-.0061 -> .0056-.0058;
  aquarium (0.5% reconnected: off) .0030-.0031 -> .0029-.0030 clamped, MAPE equal. Image means r12 / v0.1 .9997-1.0010.
  Twice the light paths on the aquarium: no gain (the chosen count is right).
- Pool (ReconTest, '-Ddisp=true' '-Dlist=0,7'): reconnection on / off agree to 0.1% per channel (the 2x-time PT reference
  itself is +-2-4%); but in this cheap 160x100 scene reconnection costs 3.3x per sample and loses at equal time (pixel relMSE
  .00056 vs .00039). It wins where paths are expensive and the water's colour noise dominates (coast, lake).
- Tests 2026-12-04: OpticsCheck PASS; Review3Test BDPT / VCM / MLT within .5% of PT; CheckpointTest fogged cellar (resumed at
  138, 301, finished 4000) and coast with water dispersion + reconnection ('-Dprops=waterDispersion=true', 90, 200, 600);
  GiCheck GI per-frame L1 .564 (v0.1 .518: the 12-04 reflection fix resamples only the diffuse part; .568 / .563 right after
  it), means within the run-to-run spread.
- Tools: work/diag TileMean.java (EXR region / Adaptive tile means, tile numbering in renderer rows), ReconTest.java,
  CheckpointTest '-Dprops=k=v;...'; work/adaptive3 run.ps1 keeps every run's full log in logs/<id>.log.
- Pitfall: `java -cp x Tool.java '-Dkey=v'` passes -D as a PROGRAM argument in source-launch mode (ignored by
  System.getProperty): put system properties before the source file.
- Real-time cost vs v0.1 (QA suite, 2560x1600, eye model on = default): +0.7..+1.5 ms optix p50 (suite-v01 / suite-r13).
  SPECTRALGI_PROFILE (gallery; the glare pyramid now has its own marks glare-src / glare-down / glare-pyr): the eye work had
  made the display pass .621 ms with the eye model OFF (v0.1 .363): the photopic / scotopic metering sums were per-pixel
  float atomics on two addresses. Now they are taken only with the eye model, block-reduced in glareSource (display's own
  block reduction is the fallback without the pyramid), and the histogram bins are warp-aggregated (__match_any_sync):
  eye off .362 ms, eye on 1.145 -> 1.014 (glare-src .28, down .06, up .15, display .52). Glare levels are float4, glareUp's
  tent is the exact 3x3 discrete kernel (5, 10, 1)/16 per axis (GlareKernelCheck: max relative difference 4e-7 to the
  bilinear taps), and a glareAny flag skips the pyramid when nothing is above display white. What is left of the eye cost
  is bandwidth: the RGBA32F DLSS output is read twice (glareSource, display); an RGBA16F output would halve it (pre-exposed
  values fit) - not tried. Walk +.15..+.19 ms (leaf / reflection fixes). With the eye model an interior is adapted brighter
  (glass view exposure 4.06 vs 1.18), and shadow-ray roulette keeps min(1, contribution x exposure x 25): glass walk +.55 ms
  (more visible noise is worth more rays; by design).
- Shader-pack offline post crashed the game in the title-screen queue (access violation in nvoglv64.dll, no Java trace):
  vanilla's texture uploads leave GL_UNPACK_ROW_LENGTH / SKIP_ROWS / SKIP_PIXELS set (logged: SKIP_ROWS 108), so a
  client-memory glTexImage2D read past our buffer. ShaderPost.clientPixelStore / restorePixelStore (all pack / unpack
  state, both buffer bindings) now wrap every client transfer (noise and custom textures, buffer allocation, the offline
  upload / readback, the centre-depth readback); processImage logs the state it found. Title queue + BSL: qa-b, qa-c
  (eye=true) both write final.png and final-post.png (work/stability/queue-post-r13b.log).
- Deployed 2026-12-04: SHA-256 68976F53CC4E8F1A... (build/libs = .minecraft/mods = QA copy = work/diag/test-r13.jar),
  OpticsCheck PASS, QA suite all 8 views OK (work/stability/suite-r13). Previous: work/diag/test-v01.jar (C0DA8D03).
  Source before the glare / display work: work/backup-before-glare-1204.
### 2026-12-04 (night): eye model removed -> light look; offline per-job shader pack; merge alpha 4/7 (backup: work/backup-before-look-1204)
- Light look = a display post-process for the rough impression of strong / weak light, NOT a model of the eye (optics.cuh
  LOOK_* / lookNight / lookExcess / lookBloomWeights, shared by post.cu and offline.cpp). Bloom: luminance excess above display
  white (LOOK_BLOOM_THRESHOLD 1) -> half-res source, LOOK_LEVELS 8 box-down levels, tent up-sum, level weights .7^k normalised
  x strength (post.cu bloomSource / bloomDown / bloomUp, former glare kernels; profile mark "bloom"). Night look: scene factor
  from the metered mean luminance (exposureState[1]; full below .01, none above .1) x per-pixel dimness on screen (display
  luminance .015...15) -> mix towards a cool grey (lookNightTint .82/1.03/1.28 x luminance): torch-lit places keep colour, dim
  parts of a dark scene go blue-grey. No eye state, no rods, no time constants, no physical-night changes (moon / night sky /
  twilight back to the pre-eye values). Bloom is added over vanilla's sky (alpha < 1 keeps the glow in the premultiplied
  composite). The OptiX fallback display (pathtrace.cu) has no look.
- Real time: CameraFrame.lightLook (default on, F7 More "Light look", config lightLook / lookBloom (Look.BLOOM .35, 0..4) /
  lookNight (Look.NIGHT .7, 0..1), -Dspectralgi.*); NativeBridge.look(bloom, night) each frame (0 = off). Offline:
  OfflineSettings.look (default off, PNG only: EXR is always radiance) via NativeBridge.lookImage (CPU, same math; Look.image).
  Measured metered means: night / torch hall ~.017-.018, sealed box ~1.5e-4, day .45-.58. SPECTRALGI_EXPOSURE_LOG=1 prints
  exposure and metered mean every 60 frames. QA: work/look/run.ps1 <id> (coast copy, 2560x1600, PromoQa scout shots in
  work/look/shots.txt; ids starting with "off" run with lightLook=false); one id per invocation.
- Offline shader pack per job: OfflineSettings.shaderPack = "" (none) / "*" (PACK_REALTIME, the pack enabled in real time) /
  a file name in <game>/shaderpacks (old job files: true -> "*", false -> ""). Settings screen row cycles none / same as real
  time / every installed pack (an imported job's missing pack stays in the list). ShaderPost.processImage loads a pack other
  than the real-time one into its own instance (offlineActive), freed on reload. render.txt: png_light_look, png_shader_pack.
  Title-queue test (qa-d.job in the QA copy, BSL with no real-time pack): final-post.png written (work/look/queue-d.log).
- OfflineSettings.MERGE_ALPHAS {.5, 4/7, 2/3, .75, .9} (default .75); 4/7 = volume-merging optimum (r ~ i^((alpha-1)/3)),
  2/3 = surfaces. Labels "4/7 (0.571)", "2/3 (0.667)"; old .67 values snap to 2/3 when cycled.
- QA hook: -Dspectralgi.qaOffline=true now also cycles the shader pack / merge alpha rows and logs the labels (it saves the
  offline defaults: back up config/spectralgi-offline.properties).
- Deployed 2026-12-04 night: SHA-256 FC4D939C17CEF053... (build/libs = .minecraft/mods = QA copy = work/diag/test-look.jar),
  OpticsCheck PASS. Previous: work/diag/test-r13.jar (68976F53).
### 2026-12-04 (night, later): leaf orientation - forests at noon were near black (user: "forest looks very unnatural, esp. leaves / noon")
- Cause (old since the start; the 11-29 jar and SPECTRALGI_FOLIAGE=0 look the same): every leaf texel scattered on the
  plane of the cube face it is drawn on. Reflection AND the translucency lobe were both around the face normal, so at noon
  a vertical leaf face got no sun at all, and the inside of a block (seen through every hole) only light through another
  sheet: canopies black wherever a face did not face the sun, pale flat tops. Controlled test (work/look/shots-cubes.txt:
  3x3x3 leaves / stone / moss cubes in the air at 948..966 150 828..834 of the coast copy, noon / morning / from below):
  stone and moss sides lit by the sky, leaf sides and underside black; the sun-facing leaf side lit normally.
- Fix (scene.cuh unpack, bsdf.cuh Bsdf::leaf): a foliage texel (kind 4 + FOLIAGE) stands for a leaf with its own
  orientation, fixed per block, face and 2x2 texel group (hash; vanilla leaf shapes are ~2 texels, per-texel orientations
  read as pixel noise): the leaves of a spherical leaf angle distribution seen through the face (cosine-distributed around
  the face normal; uniform gave many edge-on near-black texels). Bsdf::leaf: reflection / transmission decided by the leaf
  plane alone (side of wo), whichever side of the face the light is on; ns is flipped towards wo (two-sided leaf), never the
  ns -> ng fallback (makeBsdf, bidir orient, recon.cuh lanes); ng stays the face (offsets, area densities, MIS). GI reservoir
  packs leaf as translucency + .5 (giHome / giHomeScatter). Leaves are not ReSTIR GI x2 (their outgoing diffuse light depends
  on the receiver's side of the leaf: reconnection would not be exact). SPECTRALGI_LEAF=0 old model (Params.leafOff).
- Result: shaded faces show leaves catching the sun and light through leaves, undersides lit green, crowns read as volumes
  (work/look/leaf3 vs forest-on). Offline on a fresh forest snapshot (work/look/snap/canopy.sgscene, 320x200,
  work/look/leafcheck): leaf on vs off GPU PT: canopy seen from above at noon -20..-32% (the old flat tops took the full
  sun), sky regions unchanged; BDPT / GPU PT .993 with AND without the change (pre-existing on this scene, not the leaf
  model), CPU PT / GPU PT .998. OpticsCheck PASS. The light look was ruled out first (identical images on / off).
- QA script work/look/run.ps1 now takes -Shots <file in work/look> and -Jar <jar> (old jars for comparisons).
- Deployed 2026-12-04 night: SHA-256 76D85A8843F115D0... (build/libs = .minecraft/mods = QA copy = work/diag/test-leaf.jar).
  Previous: work/diag/test-look.jar (FC4D939C).
### 2026-12-05: far field, incident-light metering, sun path tilt, leaf R=T (backup: work/backup-before-farfield-1205)
- User: "whole picture / forests look bad: no GI far away, dark and strange near trees, noon shows no light, centring on
  leaves makes the picture dark". Three causes:
  (1) Exposure metered REFLECTED luminance: dark leaves filling the centre pumped the exposure, so the rest of the
  image went flat and grey. Now post.cu display() meters INCIDENT light: luminance x .18 / albedo (METER_GREY, albedo from
  the DLSS diffuse + specular guides at the render pixel, classic path a.albedo; texels below METER_ALBEDO_MIN .03 are
  skipped). SPECTRALGI_METER=reflected gives the old behaviour.
  (2) Vanilla's sun path runs straight through the zenith: noon light came from straight above and cast no visible
  shadows. Sun path tilt: a rotation about world X towards +z, like shader packs' sunPathRotation.
  CameraFrame.sunTilt (config sunTilt, default 30, -60..60; F7 More cycles 0/15/30/45) and skyTiltRadians(world).
  lens[15/16] = up x (cos, sin) tilt. WorldMixin redirects the 4th MatrixStack.multiply in method_3257, so vanilla's
  sun / moon / stars move with it while tracing (SpectralClient.skyTilt). ShaderPost's sun vector is tilted too.
  (3) Beyond the traced box (RADIUS 5 sections) vanilla's flat lighting: see the far field below.
- Leaves: R = T (PbrAtlas `_leaves` -> translucency .5; scene.cuh divides the leaf albedo by 1 - translucency, capped at
  ALBEDO_CAP, so the reflected part keeps the texture's brightness). The leaf normal lobe is cos^3 around the face (c =
  u^(1/4), mean .8), not cos^1: fewer edge-on texels.
- Far field (FarField.java, config farField default on, F7 More "Far field lighting"). The answer to the user's question
  "infer from what is computed, or compute and then shade with a shader": both. A GL pass shades vanilla's terrain
  beyond the traced box with a small lighting model whose parameters come from the path-traced near field every frame.
  - Model per channel: T = a (A + B n.y + S s).
    - a = linear(vanilla colour with vanilla fog removed) / vanilla face shade (1 / .5 / .8 / .6).
    - n comes from depth (smaller-step neighbours, snapped to an axis).
    - s = max(0, n.L) x heightmap visibility. The heightmap is MOTION_BLOCKING in a world-aligned 1024^2 R32F texture,
      recentred after a 256-block move, 48 chunks per frame (farFieldChunks); the march uses up to 56 steps.
  - FIT pass. Samples come from 48x30 tiles of traced pixels with alpha >= .99 whose traced depth agrees with vanilla's
    depth and whose fog is <= .3. Weight ((d-8)/40)^2, clamped to .05..1 before squaring: distant samples count, near
    leaves do not dominate. The normal-equation sums go into 7 RGBA32F MRT targets and are read back by async PBO two
    frames late.
  - The solve pools the channels with FIXED light tints. Key: sunTransmittance x sun zenith, or the moon colour.
    Ambient: normalised(.75 + .25 x normalised sky). A per-channel fit recoloured textures (magenta sun, pink dirt).
  - Active-set constrained least squares: A >= 0, 0 <= B <= A, S >= 0, ridge towards the previous values. It needs a
    total weight > 20, then EMA .15.
  - SHADE pass. It discards sky, pixels with traced alpha > .5, everything inside the traced box +-.05
    (Scene.tracedBox()), and pixels with fog > .92. It writes mix(film(a x model), fog colour, fog).
  - Order in SpectralClient: presenter.prepare (trace + upload) -> farField.apply -> vanilla translucency fill ->
    presenter.composite. GlState saves and restores the GL state around both passes.
  - The far field is skipped under water and in the reference mode. An exception disables only the far field.
  - Log line "far field fit:" with SPECTRALGI_EXPOSURE_LOG or -Dspectralgi.farFieldLog.
  - Typical fit (forest lake, noon): A .8-1.1, B 0-.1, S 1.2-2.2 (key tint units).
- Composite bug (old, found here): in the morning a 1-render-pixel row of bare floor showed on water at the far edge of the
  traced box. Mechanism:
  - The light look's bloom from the sun glitter made alpha-0 pixels non-black, so they were not discarded.
  - Those pixels wrote the 3x3-min depth of the traced water next to them.
  - Vanilla's water of the outside sections draws AFTER the composite, so it failed the depth test there.
  - Only with bloom: noon and t 2500 had no line.
  - Fix: Presenter's fragment shader gives alpha < .003 pixels sky depth (1.0), so bloom only goes over vanilla's sky.
  - Diagnosis runs: work/look/ffl-* (compositeDepth=false had no line; the line follows the box edge as the camera moves).
- Note on the translucency fill: it draws the RESIDENT sections' vanilla water / glass under the composite (seen where the
  traced coverage fades out). The outside sections draw at vanilla's normal stage after it (SpectralClient.traced).
- QA: work/look/run.ps1 -Runs <ids> -Shots <file> [-Jar] [-Full = vanilla comparisons too] [-Extra ",'-D...'"];
  work/look/exposures.ps1 <id> prints the exposure and far-field fit before each screenshot. Shots: shots-ff.txt,
  shots-ff2.txt (fffar / fffar2 / ffmorning at 988.5 116 835.5, ffcanopy / ffinside via spreadplayers = random spots),
  shots-line*.txt. Results: work/look/ff1..ff5.
- Tone curve unchanged: sunlit dirt reads orange in the per-channel ACES fit, the same near and far. A hue-preserving curve
  would also change offline PNGs, ShaderPost's inverse and FarField's film / unfilm.
- Deployed 2026-12-05: SHA-256 846DE6A8633B9520... (build/libs = .minecraft/mods = QA copy = work/diag/test-farfield.jar),
  OpticsCheck PASS. Previous: work/diag/test-leaf.jar (76D85A88).
- NOTE: exposures.ps1 is unreliable: the native exposure log is buffered stdout and lands in blocks, not next to the shot.
  PromoQa's "PROMO: stats" line now carries sections, quads, GPU EMA and NativeBridge.exposure() per shot.

### 2026-12-05 (later): trace the whole render distance with distance tiers, leaf ReSTIR GI, far lamps (source mid-edit backup: work/backup-midtier-1205)
- User: past 5 chunks the picture split (traced inside, vanilla-like outside); wants the far field almost as good, NN allowed,
  mind performance; leaves back into ReSTIR GI. Decision (measured): tracing the whole render distance is cheap enough and is
  exact, so the far field is now traced; the neural part that pays off already exists (the NRC ends paths into the cache at
  vertex 2 everywhere). FarField (fitted shader) stays as the last fallback beyond the trace cap. Memory ~320 B per quad
  (radius 5 -> 10: +110..150 MB of the 8 GB).
- Scene: traced radius = the game's render distance (auto, at most traceRadiusMax 12; config traceRadius n fixes it; F7 More
  "Traced distance" auto/5/6/8/10/12), Y radius min(r+1, 8). Scene.NEAR (config radius, 5) is the strict tier.
- Tiers (pathtrace.cu): a primary hit beyond NEAR*16 blocks (16-block stochastic transition) sets START_FAR; walkPass caps it at
  farBounces (config, default 3, F7 More "Bounces beyond 5 chunks") - never the NRC training paths (modes 1/3: their targets
  would teach the cache a too dark far region). With the NRC on (user) the cap saves only ~3% (paths end at vertex 2 anyway).
  Params tierDistance / tierBounces / coverageBand, NativeBridge.tiers(distance, bounces, band, lightRange) every frame.
- Coverage: covering the render distance -> coverage radius (R+4)*16, band 16 (no fade on traced geometry); else R*16 with band
  max(8, .2 R*16) and FarField under the band. Composite applies vanilla's terrain fog (RenderSystem fog colour / start / end /
  shape, position from the traced depth through the inverse view-projection; not under water / lava;
  -Dspectralgi.compositeFog=false): unfogged traced terrain ended in a hard line against the sky.
- FarField SHADE now also shades raster pixels in the coverage fade band (under the partly transparent trace) and raster surfaces
  clearly in front of the traced first hit (their section's upload is pending); full-coverage holes inside the box stay vanilla.
- Light grid: two levels (shared.h LIGHT_LEVELS 2, LIGHT_COARSE 4: 4-block cells +-64, 16-block cells +-256; level-1 cell index =
  G^3 + local, origin derived from level 0's via lightCoarseOrigin). Light table radius = (R+1)*16 (lightRange via tiers;
  48 when never set, so OpticsCheck's "lamp outside the light table" setup still holds), maxEmitters 256 (nearest).
  work/diag/FarLamps.java (9 lamps ~100 blocks out at night): lamp-band per-frame L1 .521 -> .461, means agree.
- Leaf ReSTIR GI: leaves with translucency .5 (R = T since 12-05) are exact reconnection vertices (outgoing diffuse radiance /
  coupling is independent of wo with |ns.wo|): giLeafExact, ReservoirGI ns bit 0 = leaf, giIntegrand uses |ns2.wi|.
  GiCheck -Dscene=leaves (leaf walls + roofs over a sunlit floor): per-frame L1 .149 -> .142, means 1.0000 (regions
  .9998..1.0004); room .564 unchanged. RtSnapshot canopy.sgscene unchanged (captured before R = T: no leaf qualifies there).
- Bloom (post.cu bloomSource): where vanilla's sky shows (traced alpha 0) only light above LOOK_SKY_THRESHOLD (8x display white:
  sun, moon) blooms. With the larger traced area the morning exposure rose (rd 7: 1.44, rd 14: 1.73) and the traced sky's bright
  horizon band bloomed into a white line / band along vanilla's horizon. Offline photos unchanged (they show the traced sky).
- QA (coast copy, 2560x1600, the user's dlssQuality 3, flags 1, NRC, 12 bounces; work/look t7 / t7b12 / t7old / u7 / u7old / u14
  / v7 / v14, shots-tier.txt, shots-tier2.txt, shots-morning.txt): render distance 7, view over the lake (ufar): old jar half
  traced + vanilla far lake (visible seam, sun glitter cut at 80 blocks), new all traced to the fog; GPU EMA 11.8-11.9 ms (old
  ~10.0 at radius 5; no tier cap 12.1); canopy 12.6, night with 16 torches 95 blocks out 10.9 (torch light on their platform).
  Render distance 14 (traced 12, 590k-1.4M quads): 14.0-14.4 ms, no seam at the 192-block handover. tforest at 960.5 95 835.5
  is inside a hill (x-ray view): use ucanopy (988.5 116 835.5 yaw 330 pitch 22) for forests.
- Tests: OpticsCheck PASS, Review3Test BDPT/VCM/MLT within .5% of PT, OfflineTest -DcpuTest CPU/GPU 1.0001, GiCheck as above.
- Deployed 2026-12-05 (later): SHA-256 417802AAFA62638F... (build/libs = .minecraft/mods = QA copy = work/diag/test-tiers.jar).
  Previous: work/diag/test-farfield.jar (846DE6A8).
- Open: vanilla builds only visible sections, so far sections appear a moment after a turn (FarField relights them meanwhile);
  GAS compaction not done (could halve BVH memory); lamps beyond the nearest 256 still BSDF-only.
### 2026-12-05 (evening): v0.1 release sprint - git, audit fixes, shader pack look, under-water shot, papers
- The project lives in git now (history rebuilt from the folder backups, 19 snapshots; `main` on GitHub, Apache-2.0).
  One-command build (`tools/build.py`), locations from `local.properties`. The mod version is 0.1.0 (fabric.mod.json is
  the single source; the jar is `build/libs/spectralgi-0.1.0.jar`).
- Shader packs looked almost like the plain render in promo 3. Cause: offline post-processing had no depth buffer and
  ran only `final` for BSL and Complementary. Now the motion AOV's spare channel carries the first surface's view depth
  (`depth.exr`), the post hook gets it with the frame's camera block (RenderQueue.PostView), and offline images run the
  game's tail. "Full tail" (config shaderPackFull, default on): a composite pass may read a buffer nothing wrote when no
  left-out composite pass writes it either (a G-buffer mask, seen cleared); a buffer written by a left-out pass still
  stops the tail (BSL's volumetric light buffer, cleared to white, blew the image out). Complementary runs
  composite4..final instead of final only. Look strength 50..200% (F7 More, shaderPackStrength).
- Under water, real time (found while scouting): (1) a bright band along the horizon: hits near the traced radius faded
  to vanilla's fog colour, misses had the sky's depth so vanilla's fogged far terrain showed through, and the camera's own
  ray through open water ended after 16 blocks with the horizon sky behind it. Now no fade under water, a miss has the
  depth where it leaves the traced cube, and the camera's own ray runs OPEN_VIEW = 96 blocks (scene.cuh). (2) Animated
  textures were frozen at the frame the atlas was read at, and cutout plants (kelp, seagrass) showed dark texel-sized
  rectangles where vanilla's current frame (rasterized into colour and depth before the depth-tested composite) had
  texels ours had not. SpriteMixin (SpriteContents.upload, method_45811) forwards every uploaded frame of a block-atlas
  sprite to Renderer::updateAtlas (cuMemcpy2DAsync of the rectangle) and to the Java atlas copy. GPU time unchanged.
- Adaptive, allocation: after the fixed-point rounds a global scan over the multiplier mu = R / C (25 values x light-path
  counts x 3 cost regimes of the bidirectional tiles, each polished once, same hysteresis) scores every candidate with
  the exact model and replaces the fixed point if it is 10% better. OPT-IN (SPECTRALGI_ADAPT_SCAN=1): at 3% it replaced
  the fixed point at nearly every decision (noisy statistics); at 10%, coast / lake 60 s relMSE without / with the scan
  .0271 / .0243 and .0056 / .0064: within run-to-run noise, so the default stays the fixed point. Theory and numerical
  check: PRISM papers/adaptive, reference/adaptive_ref.cpp (scan within 0.2% of brute force; plain fixed point 18% off
  on average in random instances).
- Under-water promo shot (data/promo/promo3 underwater-reef; a reef built with commands at the shelf edge of the coast
  world, tools/promo/shots/shots-reef-build.txt once, shots-reef.txt for the view). Measured at 640x360, 60 s: water
  dispersion on relMSE .21, off .068 (Adaptive); Adaptive after 30 min at 1280x720 still had fine bright speckles all over
  the water (MAPE .10): path-traced phase samples that hit the sun through the surface from water vertices close to the
  camera (light tracing has a 1/d^2 singularity there, so MIS gives them to the path tracer). Manual path tracing with
  manifold caustics: relMSE .0125 at 60 s, clean -> the shot uses it (tools/promo/jobs/underwater.job, exposure x1.8).
  The principled fix for Adaptive is a camera-beam x photon-point estimator (UPBP's BP2D) owning that light: not done.
- Other: natives of old builds are pruned from .spectralgi/native; status lines localized (Lang.english for logs);
  zh_* locales fall back to zh_cn; player manual in docs/manual.md and docs/manual.zh-CN.md.
- Known and not changed: surfaces under water keep their in-air Fresnel reflectance (f0 is not rescaled by the
  surrounding medium); block entities and particles are vanilla's (no traced shadows); light paths still split at a
  dispersive interface (under-water caustics are single-wavelength: a light-side reconnection would fix it).
- Shader packs never see isEyeInWater = 1 for water (real time and offline): the traced frame already holds the water as
  a medium, and a pack's own under-water fog on top absorbed the light twice (Complementary: the under-water promo render
  came out nearly black). F8 after a failure retries; job imports are capped (200000 files, 32 GB).
- Final checks of the sprint build (jar 69CE2394...): OpticsCheck PASS; Review3Test BDPT / VCM / MLT within 0.5% of PT;
  CheckpointTest 139 -> 286 -> 600 samples, checkpoint removed; AdaptiveTest (15 s, median relative error per pixel):
  room PT .045 / BPT .057 / VCM .066 / Adaptive .034, pool from above VCM .203 / Adaptive .0092, under water PT .456 /
  VCM .207 / Adaptive .017; reconnection off / on (60 s, 640x360): coast relMSE .0409 / .0231, lake .0139 / .0051.
- Wavelength reconnection after a review of the paper (PRISM, papers/reconnection): (1) reconSolve builds its residual
  basis from its own start point; built from the hero's refracted direction, the solver map depended on the hero and
  the "one verdict per family" argument had a gap. (2) Canonical anchor closure (anchor = lane of the smallest
  wavelength): hero polish + 6 solves instead of 13. A/B 60 s 640x360: coast relMSE .0345 -> .0184 (85.4% reconnected),
  lake .0139 -> .0063 (6.0%). OpticsCheck PASS; ReconTest Adaptive vs PT within the PT reference's noise.

### 2026-12-05 (night): OptiX IR, hit objects + shader execution reordering, live state
- Measured on the RTX 5060 Laptop, driver 621.40, headless tests/RtTime (2560x1600 DLSS Ultra Performance, 853x533, flags
  137), walk-pass ms from SPECTRALGI_PROFILE (minimum of the 120-frame reports of a 1200-frame run; run-to-run +-3%),
  scenes coast-113400 / lake2 / hall-c. Before: 12.5 / 6.4 / 3.0 ms. After: 3.6 / 2.6 / 1.8 ms. Whole frame (GPU, DLSS
  4.5 ms included): 18.4 / 14.0 / 9.5 -> 10.9 / 9.2 / 8.2 ms. Same source as PTX: 5.0 / 3.0 / 2.1; as IR with
  SPECTRALGI_SER=0: 9.1 / 5.3 / 3.1.
- OptiX IR (tools/build-device.py: NVRTC --optix-ir, nvrtcGetOptiXIR; pathtrace.optixir replaces pathtrace.ptx in the
  jar, optixModuleCreate takes either). Real-time module only. offline.cu stays PTX: as IR __raygen__offline needs far
  more registers (direct spills 19 kB at the default 128 registers, 12 kB at 255; PTX 4.8 kB / 0.4 kB): OfflineTest
  1024 spp 0.9 s (PTX) -> 11.8 s (IR), 2.5 s (IR, SPECTRALGI_REGISTERS=255). The IR module also takes ~6 min to
  compile on first load (PTX ~5). Register limit for the real-time module: 128 (default) is the fastest for both forms
  (IR walk on coast: 96: 3.9, 128: 3.05, 160: 3.9, 200: 5.2, 255: 5.0 ms - measured before the Start fix below).
- IR pitfall, found only by comparing DLSS-path images with the old jar: struct Start (camera pass) had eight bool
  members filled by brace initialisers into a local array; compiled as IR the skyNee member arrived as false in the
  walk pass (guide arrived). Sky light sampling at the first vertex was off (unbiased by MIS, noisier), the walk did not
  write the surface behind water into the DLSS guides, incident-light metering then metered the sand only: exposure
  0.39 instead of 2.33 on coast. OpticsCheck passed, reference stills matched. Start now carries the START_* word.
  With the fix: RtDlss images (coast, lake, hall, reef; flags 137 and 911) and exposures equal the old jar's within
  the repeat spread; RtStill flags 0 / 1 / 9 / 33 equal.
- trace() (scene.cuh): optixTraverse, the hit read from the hit object; no closest-hit and no miss program, one payload
  value (the ray length for the any-hit program). Alone: neutral (walk 8.6 -> 8.7 / 6.7 -> 5.8 / 2.76 -> 2.70 ms with
  the broken Start; offline PT unchanged).
- Shader execution reordering: optixReorder after the walk's own segment, hint = miss or 1 + kind of the material hit
  (3 bits). The hint hardly matters (miss / hit only, or kind + first-vertex bit: the same times): the gain is from
  regrouping live and finished paths. Rejected: reordering after shadow rays too (+8 / +3 / +16% frame time);
  reading the hit object after the reorder instead of before (no gain). Runtime switch SPECTRALGI_SER=0
  (Params.serOff; the branch costs ~3% of the walk pass). Offline: on in the bidirectional walks (bdpt.cuh advance;
  Adaptive photo job 640x360, cost per bidirectional pixel .33 -> .27 ms coast, .32 -> .25 lake, light pass 7 -> 5 ms
  coast), off in the path tracer (offlineSample: state across a trace ~2 kB; per PT sample .17 -> .25 ms coast,
  .12 -> .16 lake, OfflineTest 0.93 -> 1.95 s).
- Live state (SPECTRALGI_OPTIX_LOG=4 now prints "live state <program> N bytes" = the program's continuation stack;
  PTX before: camera 576, walk 704, walkGi 736; IR: 160, 576, 608). Walk 576 -> 480, walkGi 608 -> 512: the guide
  albedo, the demodulation record (reflectance; accumDiffuse at the end) and the surface behind glass / water
  (guideBehind, DLSS guides) are written to their buffers where they arise instead of being carried in caller structs
  to the end of the path; the pixel and the weight are read again after the walk. -6% / -3% / 0% walk time (measured
  with the broken Start). Rejected: one bit-field word for the walk's 20 flags and small counters (480 bytes and the
  times unchanged). Not done: tracing the shadow ray after the continuation is sampled (the vertex's BSDF would not be
  live across it): the lamp-behind-a-slab connection evaluates the BSDF after the ray.
- Checks: OpticsCheck PASS; Review3Test BDPT / VCM / MLT within 0.5% of PT; OfflineTest ratio 1.0000. Not run: the
  in-game QA suite, any GPU without SER (RTX 20 / 30: optixReorder should be a no-op there, unmeasured).

### 2026-12-06: Ray Reconstruction as the denoiser of offline cinema frames (promo videos)
Goal (maintainer): promo clips at 1440p from the offline renderer with a short, unconverged time per frame, denoised by
the same DLSS RR feature (DLAA) as the real-time path instead of OIDN, which flattens effects.
- Cinema `-Dspectralgi.cinemaRr=<output scale>`: one Halton (2, 3) jitter per frame (max(8, ceil(8 scale^2)) phases),
  applied as a film shift (`OfflineParams.filmShift`, `NativeBridge.offlineFilm`) to every technique: camera rays
  (raygen, CPU worker and aovPass), `bidir::pixelSample`, `filteredSplat`, `reconFilm`. The .aov dump appends
  magic 0x31305252, the jitter, the camera block and the specular albedo / roughness AOV (`OfflineAov.specular`,
  `roughness`; summed per sample into `OfflineParams.specular`); older readers (CinemaUpscale) ignore the tail.
- `tools/promo/RrDenoise.java` (JNI `rrDenoise`: the real-time NGX feature fed from host buffers): guides as
  `writeDlssGuides` (rows top first, world normals + roughness, linear view depth 1e4 for the sky, diffuse = albedo -
  specular, motion = previous position - jittered sample, jitter (.5 - jx, jy - .5)), colour x exposure capped at 64,
  frames in order. ~45 ms per 1280x720 frame. `tools/promo/render-rr.ps1`: render + RR + H.264.
- `tests/FilmShiftCheck.java`: a 1 px shift must move PT and BDPT images by 1 px (median |diff| = the seed noise
  floor). `Review3Test -DfilmShift=.3,-.2`: BDPT / VCM / MLT within 0.5% of PT.
- Two input bugs found by the A/B (RR was softer and smeared on the pool):
  1. Motion behind water / glass: the AOV surface is the one behind the interface (refracted, off the camera ray);
     reprojecting it put the refraction offset into the motion (pool flow off by tens of pixels, max 3052 px).
     Now the virtual position on the sample's camera ray at that surface's distance (primary surface replacement, as
     `guideBehind`): max |motion| 9.7 px. Also corrects the flow given to CinemaUpscale's OptiX temporal denoiser.
  2. Pixel filter: the job's Gaussian (radius 1.5, sigma .75 px) blurred each frame before RR resampled it again.
     RR frames use the box (`-Dspectralgi.cinemaRrFilter`, default .5).
- A/B, atrium orbit (promo1/rec-overview, video-nowd.job), 48 frames, 6 s per frame, data/promo/rr/ab:
  temporal instability = mean |L(t) - L(t-1) warped by the motion AOV| (display 0..255, corrected motion for all):
  RR first run .77, RR motion fixed .64, RR motion fixed + box 0.85 (sharper), OIDN 1x 2.09; OIDN on 640x360 +
  OptiX temporal 2x 2.90 (its own, old motion). Stills: RR (motion + box) as sharp as OIDN on textures, keeps distant
  sand texture and dispersion fringes on glass edges that OIDN smooths; OIDN keeps crisper caustic pattern on the
  pool floor. Verdict for video: RR; for stills: OIDN (no temporal accumulation to gain from).
- Cost: the AOV and motion state first added 64 bytes of raygen live state (2112 -> 2176) and ~15-25% to OfflineTest;
  the motion ray is now rebuilt from the film offset after the loop and the specular sums go to their buffer per
  sample: 2144 bytes, OfflineTest 975-1059 ms vs 933-1044 ms before (within run-to-run spread).
- Checks: OpticsCheck PASS; FilmShiftCheck PASS; OfflineTest cpuTest 1.0005; motion / specular AOVs of a re-render
  after the refactor equal the previous build's exactly.

### 2026-12-06: Headless showcase scenes for the intro video
- Goal: several strong scenes with camera moves for the intro video (1440p, RR / DLAA), built without the game.
  `tools/promo/showcase/` (README there): `Scenes.java` models block maps in code (`Voxel`), `Baker.java` bakes them
  into SceneSnapshot section quads with the vanilla block models from `client.jar`, `Track.java` writes Cinema
  keyframe tracks, `Showcase.java build` writes one Cinema recording per shot (base.sgscene, track.txt, shot.job,
  stills), `preview.ps1` renders stills (OIDN), `render-shot.ps1` renders a shot with `render-rr.ps1` (`-Preview`:
  640x360, 1 s per frame, as a motion check; default 2560x1440, 8 s per frame).
- Baker: blockstate variants (defaults for missing properties) and multipart, parent merging, element rotation with
  rescale, block rotation and uvlock, cullface by rotated direction, vanilla's UV shrink (4 / max(atlas width, rows)),
  water / lava (8/9 top, flow sprite on sides, faces inset .001), pane / fence / wall connections, grass / foliage /
  water tints, material words as `Materials` (foliage bit, dye colours, emitter scale and masked bit, waterlogged
  plants as emitters into water). Medium alphas go through `Contacts.add / mark` by reflection. Atlases (block
  textures, generated PBR maps) are copied from a captured scene; sprite positions are found by matching the jar's
  PNGs against the atlas (raster samples: `getRGB` brightened grey-scale PNGs; interpolated animations by nearest SSD).
  Check: the atrium's build function baked headlessly gives 3344 of 3350 non-leaf quads identical to the game's
  capture (the leaf difference is the old capture's missing foliage bit). Bake time 0.3-2 s, 7.3 M blocks need -Xmx12g.
- Scenes: cathedral (stained-glass shafts in fog, rose window), lagoon (reef and island, under water and aerial),
  harbor at night (moon, lanterns, lit village windows), ice grotto (froglights, frozen stream, lava cavern).
- Lessons from the previews (640x360, 15 s): light that reaches the scene only through refraction stays noisy at
  video budgets. The grotto with froglights behind clear-ice crystals and sea lanterns under its stream had noise
  1.6-2.6 and rainbow speckle everywhere (glass / ice dispersion); emitters facing the tunnel directly, a quarter of
  the clear ice and `dispersion=false` for that shot: 0.5-0.7. Night: exposure 14 under a low moon read as dusk;
  6 gives a blue night with warm windows (shroomlight + lantern inside). Radial island slopes show concentric
  terraces: noise on the radius makes irregular shore lines. Camera paths are checked against the blocks by the
  stills (a first harbour move went through the boathouse).
- Cathedral: the coloured confetti on walls and pews (RR could not hide it: blotches in the 1 s-per-frame preview)
  is sun light through the stained-glass clerestory scattered in the fog (a volume caustic): fog off 0.79 -> 0.27
  noise; MNEE off or the radiance clamp changed nothing measurable (the clamp is not applied to Adaptive's paths).
  The clerestory lancets are now open (white shafts through the fog, clean); colour comes from the aisle lancets,
  the rose and the apse windows, whose light lands on surfaces.
- Bug (fixed): a cinema frame with a short time limit could end inside Adaptive's measuring iterations, which never
  enter the image: black frames every 24th frame (the cinema decides again there) and runs of them after (the warm
  start needs finished decisions, so the next frames started cold and measured again). 1 s per frame at 640x360:
  45 of 193 frames black. `RenderQueue.progressiveLoop` now ends a time-limited Adaptive render only once the image
  has iterations (`offlinePasses() > 0`, at most 10x the limit + 60 s). Re-run: 0 black frames. OpticsCheck PASS.
  `render-rr.ps1` also had `$frames` (the frame folder) shadowing `-Frames` (PowerShell names are case-insensitive).
- Motion preview: `render-shot.ps1 -Preview` (640x360, 1 s per frame, RR DLAA) renders an 8 s move in 3.8 min on
  the RTX 5060 laptop GPU; RR takes 13-40 ms per frame at that size.
- Grotto, the RR motion preview still sparkled everywhere after the first fixes. The source was the
  transmissive blocks, by elimination on stills (640x360, 15 s, noise of t00 / t05 / t10):
  - as built (clear-ice crystals and icicles, a water stream): .41 / .43 / .50.
  - clear ice and water both replaced: .19 / .22 / .25.
  - only the water replaced: .36 / .43 / .47.
  - only the ice replaced: .44 / .44 / .51.
  - two to three times as many single-block lights: .57 -> .41 (t00).
  - fewer, larger light patches: worse.
  The stream is now blue ice, the crystals blue ice and the icicles packed ice: .21 / .23 / .25.
  A few clear blocks near the lights are enough to double the noise of the whole tunnel (light reaching the walls
  through them is caustic).
- Under RR the grotto still sparkled at 1 s per preview frame even with snow walls (not glossiness: the tunnel is lit
  almost only indirectly); at 4 s per frame it is clean. 1 s at 640x360 is about the per-pixel budget of 16 s at
  2560x1440, so the final budget per scene (`Def.frameSeconds` -> `frame-seconds.txt`, read by render-shot.ps1) is
  16x a preview budget seen clean: harbour and lagoon aerial 16 (clean at 1 s), cathedral 32 and lagoon reef 48
  (checked at 2 s / 3 s), grotto 64 (clean at 4 s). Six clips, 1206 frames: ~11 h.
- Grotto camera shake (fixed): the push sampled the tunnel's centre line at `Math.round(z)` for the camera and for its
  look-at point, so both moved in block steps: the per-frame yaw step swung between .3 and .87 degrees every ~6 frames
  (change of the per-frame rotation up to .31 degrees = 5 px at 1440p, 60 of 241 frames above 2 px; the other five
  tracks: below .005 degrees). The centre line is now a function of the continuous z (`DoubleUnaryOperator`): .021
  degrees (.4 px), the camera within .17 blocks of the old path (nearest block 1.33, was 1.28), geometry unchanged
  (sections identical). Measured on the RR preview frames (640x360, image shift of the central window between
  consecutive frames, its change per frame): rms .47 px before, .07 px after (`grotto-push-smooth`). Evaluate paths on
  continuous parameters; a `build` of one scene writes the sections in another order than `build all` (same content).

### 2026-12-06: final showcase renders on rented GPUs (vast.ai, Linux)
- The offline renderer builds headless on Linux: `native/platform.h` maps the Win32 subset host.cpp / offline.cpp use
  (LoadLibrary -> dlopen with "x.dll" -> "libx.so" in the same folder, GetModuleFileName via dladdr, CreateDirectoryW,
  _wfopen, GetEnvironmentVariableA); a stub `native/linux/GL/gl.h` (no GL interop headless); `ngxbridge.cpp` exports
  through visibility attributes and links the Linux DLSS SDK (`libnvsdk_ngx.a`, `libnvidia-ngx-dlssd.so.*` as the
  feature library). `NativeBridge` loads `libspectralgi.so` from `-Dspectralgi.nativeDir`. `tools/build-linux.sh`
  builds both (18 s); the PTX / OptiX IR come from the jar. Scripts: `tools/promo/showcase/{render-shot,encode-shot,
  render-stills}.sh` (README there).
- First cinema frame hung for 25+ min: the cold compile of offline.ptx (now 16 MB, 20 raygens) on one core of a
  2.4 GHz Xeon. Modules are now compiled with `optixModuleCreateWithTasks`, the tasks run on all cores
  (`createModule` in host.cpp, also used for the main module): ~8 min there, cached afterwards.
- DLSS RR through the NGX CUDA API works on Linux (driver 580 / 595), but crashed the JVM in `NVSDK_NGX_CUDA_Init`
  (a standalone C++ test passed): the JVM's 1 MB thread stack. `-Xss16m` fixes it. OIDN needs `LD_LIBRARY_PATH` to
  the native folder (its core library is not found through the RPATH).
- Fleet: 4x RTX 4070 SUPER on three hosts (KR 1, ID 2, US 1; $0.41/h together). Budgets per frame are ~8x the laptop
  plan (`frame-seconds.txt` x 8, reef x 10): harbour / aerial / glide 128 s, cathedral 256, reef 480, grotto 512 (split
  over the two GPUs of one host); ~25 h per GPU. Stills 2560x1440, 900 s, OIDN.


### 2026-12-06 (later): promo shots reworked — lagoon dropped, "sakura-stream" added

- After a look at RR-denoised samples the two lagoon shots were dropped (flat daylight, no beauty). Replacement, under
  the promo's theme "when light takes shape": `Scenes.sakura()` / shot `sakura-stream` (10 s) — a clear stream through
  a cherry grove; the camera starts on the floor of a 5-block pool (a stone lantern and a lantern on a fallen trunk,
  coral, seagrass), rises through the surface (the surface falls midway between two frames) and glides upstream.
  Refraction (caustics on the sand, the surface seen from below), scattering (mist on the water, slight in-water
  turbidity), translucent blossoms. Sun from the left at 32 degrees.
- Found on the way: Baker tinted cherry / azalea leaves with the foliage colour (their model has tint indices but vanilla
  registers no colour) — fixed; stills of a camera under water were rendered as if in air (the snapshot's
  `cameraMedium` was always 0) — `Showcase.build` now sets it; under water, sun glints through the wavy surface sparkle
  at video budgets wherever they are in view (sun ahead of the camera: the whole surface sparkled; to the side: clean);
  mist lit from the front glared white. Preview stills were rendered on a rented host (`preview.sh`), not locally.
- The night shots were noisy at 128 s: harbor-village is redone at 256 s (split over both Indonesia GPUs), harbor-glide
  rendered at 256 s. Final budgets: cathedral 256, harbour 256, grotto 512, sakura 480 s per 2560x1440 frame; grotto
  and sakura split over 3 / 4 GPUs (FIRST / frame count, raw frames rsynced to one host, `merge.sh` runs RR + encode).
- `edit-promo.py`: five shots, title "When light takes shape" / "当光拥有了形状".

### 2026-12-06 (night): EXR frames for a local grade; the FIRST split never worked

- The edit moves to the maintainer's machine, graded from half-float OpenEXR frames downloaded as they render.
  `RrDenoise -Dexr=<dir>` writes each RR frame as a scanline EXR (B/G/R half, ZIP with OpenEXR's byte split + delta
  predictor, own writer; the shot exposure is baked in and stored as `spectralgiExposure`); checked with ffmpeg's
  decoder and an independent Python reader: after the display curve within 1/255 of RrDenoise's PNG (ffmpeg's EXR
  decoder clips at 1.0, so its pixels above 1 differ). ~13 MB per 1440p frame (PNG 7.5 MB). `-Dfollow=true` denoises
  frames as the renderer completes them (waits for the full `152 + 68 w h` byte dump); `rrlive.sh` runs it per part.
- While wiring that up: the split renders' later parts (FIRST=89 / 178) had rendered frames 0..58 again. Cinema's
  resume tests the frame's last output, the PNG preview when the job writes one, and the placeholders were `.aov`
  only; 2 GPUs x 8.5 h duplicated Korea's frames. render-shot.sh now also makes `.png` placeholders; grotto re-split
  89..164 / 165..240 and sakura re-split so the four GPUs end together.
- The download link from the hosts is ~9 Mbit/s per connection: `fetch-exr.py` pulls the hosts in parallel.

### 2026-12-07: split parts ran past their end; the downloader hung; local grade and edit

- The split parts never stopped at their last frame: render-shot.sh hands `[frames]` to PromoVideo, but Cinema renders
  to the end of the track, so Korea's grotto 0..88 went on to 165 and Indonesia's 89..164 to 194 (~11 GPU hours of
  duplicates; the watcher only looked for finished jobs and new files, both of which kept coming). render-shot.sh now
  ends a part the way FIRST starts one, with placeholders for the frames after it (Cinema checks them per frame, so
  placeholders added to a running part stop it too), counts only real frames, and deletes the placeholders in every case.
- `fetch-exr.py` sat 13 h on one `ssh ... tar cf -` whose link had gone quiet: ssh now runs with
  `ServerAliveInterval=15` / `ServerAliveCountMax=4`. That catches a dead link but not a live one whose transfer
  stalls: a stream from Indonesia stopped after 18 frames and sat 3.5 h with the keepalives answered. Each tar stream
  now has a watchdog that kills it after 120 s without a byte; the round reports the host as failed and the next
  round resumes from the last whole frame. Korea -> here runs ~0.4 Mbit/s per connection and drops streams ("unexpected
  end of data"), four connections together ~1.2 Mbit/s: the downloader now pulls each host over 4 interleaved
  streams of 6-frame tars, and a dropped stream retries its remaining frames at once (it used to idle until the round
  ended). One more hang: an ssh stayed up after its tar had ended and every frame was written, and the wait for it
  (after the watchdog had stopped) blocked the round for 50 min; the wait now kills ssh after 30 s.
- With $8.43 credit left the rest of sakura was re-split to end together (Korea 0..71 at 480 s, California 72..153,
  Indonesia 154..216 and 217..240 at 400 s), and the stills are taken from the final EXR frames instead of separate
  900 s renders.
- Local side: ffmpeg 9.1 (gyan.dev essentials, sha256 checked). `grade-promo.py` grades the EXR frames with Grade.java
  into ProRes 422 HQ clips (cathedral: 193 frames in 13 s on 24 cores; a clip frame is within 3/255 of the graded
  still at the 99th percentile, the rest is 4:2:2 chroma at coloured edges). Grades so far: cathedral -0.2 EV,
  contrast 1.15, warm, vignette (the haze read flat); grotto -1.3 EV (the snow clipped near white at exposure 2.5);
  harbor-glide -0.3 EV, contrast 1.2, cool, vignette (the moonlit sky read grey-flat); harbor-village -0.1 EV,
  contrast 1.12, slightly cool (already well exposed at dusk).
  edit-promo.py runs on Windows (YaHei captions, `.mov` clips); a stand-in cut checked title, captions and end card.
- The host-to-host link turned out to be ~1.2 Mbit/s (Korea -> Indonesia), far too slow for 250 MB AOV dumps, so the
  full-sequence merge across hosts is dropped: `rrfinal.sh` gives the parts that rendered on one host a single RR
  history (grotto 89..240, sakura 154..240; village is whole on Indonesia), and the other parts' live frames are final.
  Checked at grotto's Korea/Indonesia seam (88 -> 89): frame-to-frame difference 19.3 against 17.4..18.6 around it,
  brightness continuous, fine detail within 4%; no visible jump, so no warm-up frames.

### 2026-12-08: promo delivered; sakura seams; fleet destroyed

- All renders ended at ~00:35 UTC (sakura's final RR pass on Indonesia, 154..240, ~15 s a frame, mostly reading the
  250 MB dumps). Each host was destroyed as soon as the state file showed every frame it served downloaded with the
  right size and nothing left running on it (California 00:10, Korea 00:25, Indonesia 00:38 UTC). Spent ~$20.0 of
  the $20 budget plus $3 reserve.
- Sakura seams: Korea -> California (71 -> 72, live frames on both sides) is smooth (brightness keeps its slope,
  detail +3% for one frame). California -> Indonesia (153 -> 154) is not: 154 is the first frame of the final RR pass,
  with no history, and up to 20% brighter in places than 153 and 155 (a one-frame flash; scaling cannot fix a
  non-uniform error). `grade-promo.py` replaces it in the clip by the mean of the graded neighbours (`REPAIR`), the
  EXR stays as rendered; brightness then runs 87.0 / 86.6 / 86.3, and the blend reads as motion blur at 24 fps.
- Grades: sakura +0.15 EV, contrast 1.1, saturation 0.95, a little less green (the underwater half reads strongly
  cyan). Stills come from the final EXR frames: cathedral 96, sakura 200, harbor-glide 0, village 192, grotto 160.
- Edit: one-pass x264 at `-b:v 40M` averaged 35.6 Mbit/s (the black title and end cards cost nothing), two passes
  39.0. `-color_primaries` / `-color_trc` were not written by ffmpeg 9.1 here (only the matrix); the `setparams`
  filter before `format=yuv420p` tags all four. Cuts: 47.9 s, 2560x1440, 24 fps, zh and en.

### 2026-12-08: promo recut as a real promo (soundtrack, transitions, particle logo)

- The first cut (five clips with cross-fades, burned-in captions, silent) was rejected: a promo needs music, designed
  transitions and an ending. The new edit keeps the graded clips and replaces the rest, all local and CPU only.
- `Music.java`: an original soundtrack synthesised in Java (no samples, nothing to license): 120 BPM in D minor so
  one beat is 12 frames at 24 fps and every cut lands on a beat. Supersaw pads, pluck arpeggio, FM bells, supersaw
  lead, synthesised kick / clap / hats / crash, risers, impacts, Freeverb and a ping-pong delay, kick sidechain, a
  master low-pass while the sakura camera is under water that opens at the surface (source frame 128 = 18.0 s), and a
  look-ahead limiter. The minor key resolves to D major when the logo locks. Without listening, the mix was balanced
  by measurement: per-bus RMS per section (`-Dstats=true`; the kick sat 10 dB over the pads, now -3 dB, the lead
  +2.3 dB) and loudness (ebur128): -13 LUFS integrated, peak below -1 dBFS.
- `Promo.java`: the picture, composited in linear light (decode via an sRGB LUT, light layers added as
  1-(1-base)exp(-L)). Intro: a line of spectral light draws, the theme line reveals glyph by glyph, the line opens
  like a slit onto the cathedral (8 s, the first impact). Transitions, after the user asked for a modern, minimal,
  elegant and smooth style (a first version with a rainbow prism band, a white zoom flash with radial blur and
  chromatic aberration was too loud): a soft diagonal wipe with a hairline of light and a little parallax (cathedral
  -> sakura, 1 s), a defocus dissolve (sakura softens and pushes in, the harbour settles into focus, 1 s), a
  light-first dissolve weighted by the incoming frame's luminance (the village windows arrive first), and a slow fade
  to black after which the line returns and opens onto the grotto (the drop, 36 s). Lower-third captions: index, spectral rule, caption wiped in,
  English feature tag. Ending: the last grotto frames dissolve from the edges inwards into ~110k light particles
  (coloured by the frame) that spiral into the SpectralGI wordmark (Century Gothic, "GI" in a spectral gradient),
  the letters landing left to right in spectral colours, then lock in white at 50 s with a flash, a dispersive
  shockwave ring, a glint and the tagline.
- Bug worth remembering: a particle's spiral turned by a fractional number of extra turns, so it ended on the right
  radius at the wrong angle and the letters never formed; the extra rotation must be whole turns.

### 2026-12-12: forest light, frame pacing and underwater estimates

- Forests: use leaf transmission in metering, face-anchored cutouts and a surface-distance fade. Keep the
  occlusion depth separate from that fade. Test against the sky captured before terrain, not another copy
  of the trees. Reproject a single unblended frame only on small pure turns. See `docs/validation.md` for
  matched camera tracks, limitations at short trace radii and the remaining cost of the OptiX fallback.
- Real-time Adaptive measures GPU time, not the offline estimator variance. Bound the timing influence of
  stalls, count actual misses, and limit queued tracing to one frame by default. Measure frame pacing on
  matching stretches of a flight without screenshots; screenshot readback alone changes frame time.
- Offline Adaptive: measuring passes advance the random stream, not the image count. Non-merging BPT draws
  a fresh shared packet even on measuring passes. Compare at fixed image counts for the accumulation result.
- Consistent PT tiles in water gather caustic photons along the camera segment. A separate plane test in
  the surface mergers fixes an overbright stair riser. Comparing two seeds did not reveal this shared bias;
  independent PT and BDPT did. PRISM records the corrected arms, references and measurement protocol.
- `tools/promo/showcase/films.py` edits the five graded shots and the bilingual walkthrough. It avoids the
  discontinuous waterline and draws the comparisons from raw renders and a 900-frame flight.

### 2026-12-12: SpectralGI v0.2

- The public name is v0.2. Fabric uses `0.2.0`, so the build produces `spectralgi-0.2.0.jar`.
  The only entry changed since the final forest QA build is `fabric.mod.json`. The production OptiX
  suite passed on the repackaged jar. See `docs/validation.md` for the two archive hashes.
- Build deployment and QA use the version in the selected jar. Stage and check it first, then move other
  SpectralGI versions to `.spectralgi/rollback/`. Do not delete other mods with a similar filename.
- For the launch film, keep the graded offline sequence separate from the in-game footage. The canopy
  and pine comparisons use matched camera poses, not two different parts of a flight.

### 2026-12-13: three films, a director in the game, a new site

- The launch film tried to be three things at once. It is now three films with one job each (`tools/film`): a short
  film recorded in the game, a showcase that only shows offline renders, and a walkthrough of how the light is
  computed. The site was rewritten around them.
- `Film.java` is a director inside the mod (`-Dspectralgi.film=`): it replaces the game clock (every rendered frame
  is 1/24 s of game time, for the client and the integrated server), drives the player and the camera from a script
  and pipes frames to ffmpeg. A take is therefore repeatable frame by frame whatever a frame costs, and the same walk
  can be recorded twice with different settings (the walkthrough's raw / reconstructed wipe).
- Third person needs the player in the traced picture, not rasterized on top of it: `tracedEntities` puts chosen
  entities into a second entity section that camera rays see (key y + 2 ENTITY_KEY_Y), with last frame's corner
  positions for motion vectors, and the game skips drawing them. Other entities stay secondary-only as before.
- Emitters in entity sections were already lights. A block display of an emissive block is therefore a movable area
  light, and with `view_range:0` the game does not draw it while the tracer still captures it. `14-fall` uses one for
  the dragon's death rays (untextured triangles the capture ignores). The first three takes showed no light at all:
  the camera stood below a ledge and saw only faces turned away from it. Check where a light can reach before
  doubting the light table.
- New block emitters for the places such a journey goes (`Materials.classify`): nether portals, lit cave vines,
  glow lichen, crying obsidian, lit furnaces, blast furnaces and smokers, the lit logs of a campfire, lit copper
  bulbs. They change how these blocks look for everyone, not only in takes. `tools/qa/shots/shots-entities.txt`
  shows them at midnight, and three mobs in sunlight: against the v0.2 jar the daylight views agree to 0.02 of 255
  in mean luminance (the game still draws the mobs, the tracer still casts their shadows) and the night view differs
  by the new lights.
- The ambient floor can be set per shot (`set ambient`, `CameraFrame.ambient`): .03 in the End, where no light
  reaches most of what the camera sees. It returns to its default with the next shot.
- Entity selectors skip dead entities: nothing addressed with `@e` moves a dying dragon. It rises 0.1 block a tick;
  frame the shot for that.
- Colour: ffmpeg converts RGB to YUV with BT.601 unless told otherwise, and the edit tagged the result BT.709. Flat
  patches came back with green 200 -> 172 and red 200 -> 214. `cut.py` now names the matrix in every conversion
  (clips, stills, titles) and the round trip is within 2 of 255. The earlier films were cut with the old default.
- The walkthrough is drawn on a canvas by a page that takes the film time as its only input, and a headless browser
  renders it frame by frame (6 frames a second at 1440p). Variable fonts, gradients and glows come for free, and the
  narration lives in one JSON file that times the picture, the subtitles and the script for a voice. Archivo's
  multiplication sign fills in as a blot at light weights in a canvas: it is drawn as two strokes.
- Figures need raw renders: `PromoRender` takes `-Ddenoiser=NONE` and `-Dsamples=N`; `SPECTRALGI_ADAPTIVE_TILES`
  writes the final tile decisions of an Adaptive render. The site's Adaptive card and the film show that map
  instead of an illustration.
- A web copy of a film must fit the 25 MiB limit of the asset bundle. Grain costs most of the bits at that size, so
  the web copies are cut from the picture without the grain of the master's look, as H.264 and AV1.
- The walkthrough was written to say that reconnection lowers the estimated error at equal time, as the two
  original GPU runs had. The rerun for its figure did not agree: on the coast view, 60 s, the estimate rose by 43 to
  73% at 1280 x 720 in five pairs (release jar and working tree) and fell in four of five pairs at 640 x 360, by 4 to
  31% (`docs/validation.md` has every pair). The sentence and the figure were changed to what was measured: a
  cleaner and costlier sample that does not always pay at equal time. Why the gain shrank since the original record,
  and what longer renders do, is open.
- The same film planned a split screen of path tracing against Adaptive at equal time. The one pair rendered for it
  (cavern, 1280 x 720, 90 s) had the lower estimate for path tracing, with no bidirectional tile chosen. It was not
  repeated; the film shows the tile decisions of the 2560 x 1440 still instead of a comparison.
- Narration pace was first set by eye and came out at up to 6.4 Chinese syllables a second with 0.4 s between
  sentences: no room for a voice. The times now live in `script.json` alone (at most 4.85 syllables or 2.94 English
  words a second, 0.8 s between sentences) and each scene maps them to its design clock with `warp()`.
- Two things went wrong around the GPU. A game started by `Launch.ps1` gets its JVM options from an argument file,
  so a search for `spectralgi.film` in command lines found no game, `quit` did nothing, and a second instance hung on
  the first one's world lock. And a PowerShell one-liner that stops processes by matching their command line matches
  itself: it ended before it reached the renders, which then shared the GPU with two runs of a comparison (discarded)
  and with one still (rendered again).
  `shoot.py` now reads the argument files, and refuses to start while another Minecraft runs on the machine.
- Without DLSS the real-time tracer renders at most 1280 wide and adapts the width to its time budget. For a raw
  frame of the size Ray Reconstruction receives: `-Dspectralgi.maxWidth=1707 -Dspectralgi.adaptive=false`.
- Workspace cleanup, about 100 GB: the throw-away game directories and captured frames of the December forest and
  flight work, benchmark render outputs, extracted native libraries and the earlier promo's previews and editions
  are deleted. Kept: every CSV, JSON, script and log of those runs (`archive/records-2026-12-13`, 19 MB), the raw
  EXR frames and graded clips of the five cinema shots, and the released v0.2 jar as
  `data/baseline/spectralgi-0.2.0-release-e083d66d.jar` (a default build overwrites `build/libs`). The earlier
  walkthrough and launch film can no longer be rebuilt: their reef, noon, flight and pan inputs were among the
  captures.

### 2026-12-18 and 19 — Spectral preview, sampling and scene extensions

- Split camera work from the wavelength walk. A camera sample still uses four continuous
  wavelengths. Complete dispersive splits can run in a scalar kernel, keeping the reflection
  and queue overflow in the packet walk. Checked the rotation in the wavelength alias table,
  common random stream and signed film against the inline path. [Live transport](live-spectrum.md)
  describes the memory budget, asynchronous compilation and compensated sampling schedules.
- Kept the full photo estimators and separately tested their light sampling. Fixes include
  the cell at a water wall, grazing equiangular proposals and the density of a lamp reached
  from a local distribution. The [comparisons](transport-validation.md) include runs where
  fewer samples per second or a brighter rare path outweighed the variance gain. Manifold
  sampling remains opt-in.
- The [graphics program](extensions.md) and the [batched Java tracer](ray-queries.md) use
  the same scene and spectral conventions. Shader changes, a new camera and a changed medium
  must invalidate the corresponding histories. Short-circuit absent stages in the fixed walk.
  Changing the proposal of a whole wavelength rule still leaves its four hero choices uniform.
- Added measured spectral inputs and local scattering models. [Materials](materials.md)
  distinguishes the optical constants and laboratory data from the mapping to vanilla
  Minecraft blocks. In particular the two glacier measurements are proxies for the two ice
  blocks. Closed snow and ice shells can exchange light across the thickness. Open charts,
  unknown surfaces and mismatched back faces cannot.
- [Daylight](daylight.md) now includes continuous atmospheric transfer, moving cloud volumes
  and their own sunlight attenuation, night sky and lunar phases. Live and high-quality shadow
  marches use different budgets. Replacing a hard cutoff with continuous attenuation near
  the end of the optical-depth interval improved agreement with the longer march. Weather
  tracks keep wave, cloud and precipitation clocks distinct.
- Preserved the vanilla mesh capture and the optional Sodium paths. A distance tile supplies
  background geometry when fine terrain is unavailable. Re-check column heights and section
  overlap after changing that boundary. See the [archive fixtures](testing.md#archived-terrain-atmosphere-and-water).

### 2026-12-19 and 20 — Recording, the shutter and moving water

- The asynchronous recorder starts at the first traced frame. The queue streams recordings
  and verifies the input and completed output files before resuming. The movie index uses a
  file lock, lengths and CRC32C. A cancellation can interrupt a pass and leaves the current
  frame unpublished. Photo and movie denoisers are independent. Selecting PNG alone avoids
  writing an EXR for every test frame.
- [Shutter exposures](camera.md#exposure-over-time) integrate the camera, the recorded
  scene and moving weather in signed linear light. A moving emitter at three times and
  16 spp per time agreed with independent films to a relative L1 error below 2.3e-8 on
  CPU and GPU. A fixed camera beside a passing boat and a following camera were also
  compared to equal-budget instantaneous exposures. A nonzero film shift still applies
  to the entire shutter, including camera and light splats.
- [Moving hulls](water.md#moving-hulls) use a short, replayable pressure history on a wet
  grid at the camera. Wake aeration, ballistic spray and vanilla dry interiors are distinct
  effects. A dry mask is a local exclusion. Using it for the whole camera-medium survey
  lost the water above some submerged rays. Query the unmasked boundary first, then test
  the point against the dry volume. A second bug used the preceding frame's geometry to
  decide the medium. Probe the prepared frame and expose that same effective medium to
  reconstruction, weather and the Java tracer.
- Rechecked a 151-frame diving camera. The former blackout at frames 111 through 118 was
  gone. In an offline seek, frame 118 matched the sequential PNG byte for byte. A moving
  camera is essential here. A correct static shot on either side of the interface did not
  cover the failure.
- Limited the Clenshaw sweep to its possible support and kept the edge coefficients in
  contiguous arrays. The new Gaussian has a guarded rounding fallback. Dense grid checks,
  30 paired live images and their exposure and medium records agreed. [Water](water.md)
  includes the individual solver and frame timings.

## 2026-12-20

- Group surviving lanes by phase and medium before solar sampling, only
  on the fixed scalar transmission walk. [Live spectrum](live-spectrum.md#grouping-surviving-scalar-wavelengths)
  reports paired timings, including an interior result that changed sign
  in a second test. Two experimental reorder placements (after free flight
  and on the packet walk) failed to launch reliably with CUDA error 700.
  Neither is included. The failures alone do not identify a driver bug.
- Added `-FreshWorld` to [scripted shots](../tools/qa/shots.ps1). Reusing a
  save carried a floating material test platform into an unrelated lake
  take. A ray through the water hit its underside above the boat. Shooting
  in a locked, independent copy of the original lake returned sky on the
  same ray and left the source world byte-identical. Replayed 151 diving
  and 190 turning frames. The old capture is still useful for paired tests.

- Added a weather-driven [glass surface](materials.md#rain-on-windows) to vertical
  glass and stained glass. A finite-angle chord map keeps both planes
  reversible in the collapsed droplet model. An earlier grazing transform
  trapped enough energy in repeated reflections to miss the glass-side
  furnace target by about 2.6%. The new two-sided tests measured 0.9988
  to 1.0008 across the cases in [rain_glass.cpp](../tests/native/rain_glass.cpp).
  The optional `glass_water` stage can replace the cap slope and coverage.
- Applied the projected-area adjoint to RGB water photons. The light
  walk now takes the same correction as the spectral walk, using the
  normal already computed for the interface. The [wave frame check](../tests/native/wave_frame.cpp)
  exercises 500,000 incident directions, 32,768 RGB solves on both faces
  and four furnace tilts. Maximum absolute furnace error was 0.000402.
- Separated shader pack offline playback from live history. Restore
  texture and sampler bindings, pixel pack and unpack state, and indexed
  blend and colour masks. A second attachment with a different blend
  equation exposed an OpenGL 3.3 ARB fallback error. Both that path and
  the 4.6 core path passed [the hidden GLFW test](testing.md#shader-pack-playback).
  Captured wetness, time and thunder now reach the pack.
- Pin the selected pack for an offline job. Hold the frame until the
  game thread has finished drawing, encode the post PNG on the worker,
  then publish the AOV, receipt and status. Include effective sources,
  textures, linked passes and look controls in the resume identity
  whenever the job actually uses a pack. The extra SGI2 bit is appended
  after the existing planes. Unstyled jobs keep their original signature.

### 2026-12-20 — Window visibility, particle focus and sub-frame clocks

- The original visibility ray stopped at a clear pane. The
  [projected window](materials.md#a-window-between-the-eye-and-a-falling-particle)
  now checks a single parallel slab on the path to a drop or flake. For
  80,000 numerical tests, the maximum Snell, endpoint, solid-angle and
  velocity errors were 4.63e-6, 4.45e-6, 1.07e-5 and 4.51e-4.
- Reuse the pupil map for transport and [airborne weather](camera.md#rain-and-snow-through-the-lens).
  With a flag across the pupil, integrated opacity was 0.50178 of the
  unmasked view for rain and 0.50164 for snow. The standalone ray query
  matched both native detector images. With no window, projecting from
  local coordinates avoided the 0.30% drift at an origin shift of 1024.
  Sharing the same raster loop across lighting branches also removed
  subpixel coverage changes when a lamp toggles.
- Tested both sides of a wet window in independent Fabric and Sodium
  0.8.15 worlds. The latter loaded 1,681 generated atlas materials and
  linked the depth-independent test pack. Captured five views at
  1600 × 900, with 1067 × 600 spectral transport and DLSS reconstruction.
  In [PaneRainTest](../tests/PaneRainTest.java) the wet to dry ratio of
  mean green radiance for a finite lamp was 0.78851 for GPU path tracing,
  0.78950 for Embree, 0.78745 for live spectral, 0.78493 for live RGB and
  0.78742 for bidirectional tracing. This depends on the lamp's extent.
- The cinema clock also advanced rain during an open shutter. Applying a
  full streak at every midpoint integrated that motion twice. Share the
  stratum duration with the spray generator. Carry the time residual to
  the lattice and wave phases. [The nine-stratum test](testing.md#rain-glass-and-the-camera-shutter)
  reduced relative L1 opacity error from 0.3772 to 0.0450, near midnight.
- Keep the scene-frame offset in the transmission runner separate from
  the elapsed-time counter. The three capacity checks still passed with
  the corrected timer and completed in 6.17 s with a warm driver cache.

### 2026-12-20 — Camera sequences and the cost of a wet pane

- Use a scrambled digital net for independent PATH and BRANCHED camera samples.
  The detector inputs and early decisions have fixed dimensions. Split descendants
  must never reuse the interface variate that created them. Replay the pupil
  and filter by sample index for motion. The photon and adaptive estimators
  retain their existing sampling laws. See [ray queries](ray-queries.md#reproducible-samples).
- The earlier prototype and the compact recurrence match in all 11 × 65,536
  columns evaluated as points. The native and Java tests digest all axes
  across the first rollover. Prism Path revision 6 carries roulette seeds with
  the queue. IntegratorParity checks identical guides and signed colours at
  passes 65,535 and 65,536 when processing reversed subtiles.
- Passing a surface member by reference into the droplet routine raised
  OptiX live state from 224 to 352 bytes in transmission and 768 to 864 in
  packet transport on the RTX 5060 Laptop GPU. A local normal restores those
  sizes. Changing only the wet marker left both large. In two orders at
  1067 × 600 reconstructed to 1600 × 900 the mean full frame times changed
  by −4.95 / −3.45% on the turn, −6.08 / +0.21% on the dive and −5.44 /
  −8.68% in the storm. Same medium on all frames. The storm exposure
  matched exactly. The turn and dive differed by at most 0.00222% and
  0.0627% respectively. The strict history test detects both changes.
  The three separate signed transport replays at 272 × 153 for eight frames
  had maximum component differences 2.24e−7, 0 and 3.73e−9.

### 2026-12-20 — Rain and snow at the pier

- Added an optional [3D biome field](daylight.md#rain-and-snow-in-one-frame).
  The uniform path still accepts the old camera records. A mixed scene
  adds 348 floats ahead of the program, including its own tag and version.
  Only the 160 ordinary camera values go into the launch parameters.
  Validation rejects bad versions, tags, spacing, reserved phase values
  and nonzero padding. The test with a full-length shader now checks
  both record sizes and removing a map after attaching a program.
- The Sodium 0.8.15 run at 1600 × 900, spectral transport and DLSS Quality
  captured the same 3305 rain / 791 snow samples with the eye on either
  side of the pier. Replacing the river biome on the right with desert
  changed 793 samples to dry and retained all 791 snow samples.
  The capture tool sets clear weather before each shot. The corrected
  shot list reapplies rain after each move.
- In the isolated window test the local map and uniform rain agreed
  to all eight printed decimals on the CPU and GPU separately. Both
  controls include the same cloud cover and camera-local atmosphere.
  In a separate ray query, the camera was dry and the window was wet.
  The shader saw 1306 wet sites in 8192 uniformly spaced probes.
- Checked the example Java integrator against native unidirectional
  transport on the lamp (131 × 67, six runs of 24 samples) and
  mixed-weather pier (64 × 36, six runs of 32 samples). The ratios
  of mean luminance were 0.997624 and 1.001183, each within one
  estimated standard error of parity. These compare the light
  transport before displaying the separate precipitation layer.

### 2026-12-20 · Live frame lifecycle and linear readback

- Split live dispatch, resource preparation and reconstruction into
  `live_frame.cpp`. The pure frame policy has a host test for motion,
  changed lightning positions and flag combinations. The refactor
  passed the 19 checks in its GPU run with the same device programs.
- Added opt-in reconstructed RGB readback for game QA and headless
  preview. It uses bounded staging and the current render surfaces.
  A blue signal of 0.1 with gain 3.5 read back as 0.10000 through
  Ray Reconstruction and 0.10004 through OptiX. Checked signed color,
  byte buffer slices, invalidation after resize, timing, lightning,
  post effects and sampling on the packaged implementation (6/6
  including class compilation).
- Reproduced a night brightness loss on a snowy pier in the Sodium
  test world. A 16-chunk capture contained all 2033 sections. At
  1280 × 720, raising the light range from 48 to 224 blocks increased
  the replay table from 70 to 4563 faces and reduced mean unexposed
  deck luminance from 0.00191 to 0.00093 under auto exposure. Fixed
  exposure at 128 reduced it further. Track this as a live sampling
  and reconstruction issue. A small scene alone misses it.

### 2026-12-20 · Replaying a light table

- Snapshot v5 stores the live distance tiers, coverage transition and
  light search radius. Both camera-only and full reads check every field.
  Keeping the old defaults still writes version 3 or 4. The independent
  photo renderer ignores these settings.
- The Java validation run passed 34 checks including legacy scenes,
  a base camera in a v5 scene, a graphics extension and invalid fields.
  With 176 blocks, an 80-block near tier, a 16-block band and three
  far bounces, a headless preview restored the same 4506 emitting
  faces as the in-game capture. A CLI override allows comparisons
  against earlier scenes.

### 2026-12-20 · Changing geometry without rebuilding local lighting

- Keep the light table across non-emissive replacements. Rebuild when
  a section gains, loses or changes emission or a sorted section edit
  renumbers any emitter in the acceleration structure. The latter
  invalidates the reverse MIS keys even when every lamp stays still.
  `LightGridUpdateTest` checks insertion on either side of an emitter,
  replacements, deletion, a change in radius and movement of the viewer.
  The selected GPU group passed 6/6 including class compilation.
- Compared a fixed replay of 2033 sections and 4506 emitting faces
  while replacing a non-emitting secondary-ray entity every frame
  at a constant section key. Balanced spectral transport, no DLSS,
  640 × 360. Discarded 48 frames per run and timed the next 240, from
  section upload to return from the draw. Separate sample readback
  follows each timed interval. ABBA median wall times 73.36, 13.10,
  12.73, 74.91 ms. All four runs produced identical checksums of two
  raw channels sampled at every seventeenth pixel on each frame.
  This measures redundant table construction in the original build
  on this PC. There is no equivalent gain on unchanged static geometry.

### 2026-12-20 · Host cost of a full rebuild

- Moved collection, atlas measurements and reverse indexing to
  `native/emitter_table.cpp` in both build scripts. The average of
  36 texels per face now uses a 256-value lookup evaluated with the
  same host sRGB transfer. The shader and spectral measurements on
  light hits are unchanged. Select entity lights by their actual
  position, since an entity batch can span several section boxes.
- Isolated the cost of texel conversion with table reuse disabled
  in a comparison build. Using the same replay as above, median wall
  times over 144 moving frames in BAAB order were 15.65, 74.73,
  73.93 and 14.73 ms. B uses the lookup. All sampled pixel signatures
  matched. A render stream event pair may include time waiting for
  host work before a launch. Do not count that as GPU shader time.
- With both optimizations and a separate compilation unit, a 240-frame
  repeat took 12.79 ms at the median and 13.12 ms at the 95th percentile.
  Eleven checks passed including the extended light edit test, which
  now also places a nearby lamp in a distant entity batch. A host test
  checked the sampling mass of 1,000,002 light faces and reverse densities.

### 2026-12-20 — Small lights above caves

- A median split can put a lantern and a large patch of lava in one
  leaf range of the sixteen-slot cut. Split the widest axis at its
  geometric centre, falling back to the median below a 1/16 fraction.
  Refine by sphere distance and root power, then assign local mass with
  a softened inverse cube. This changes proposals only. Keep global
  draws, representable CDF intervals and the matching reverse density.
  In `tests/native/light_tree.cpp` four deck fixtures amid 4480 buried
  faces received 0.972 of the local mass on average (minimum 0.957)
  versus 0.589 (minimum 0.293). The dark-table case is also covered.
- In two batches of eight offline 256 × 144 estimates at 32 spp, divide
  per-pixel variance by squared luminance from the other batch, floored
  at 5% of its frame mean. New/old ratios for night pier, lantern,
  interior, wet pier, forest, sky, dive, wake and ice were 0.745, 0.898,
  0.534, 0.711, 0.945, 1.042, 0.996, 1.030 and 0.806 respectively.
  The corresponding raw Y ratios were 0.991, 0.996, 0.864, 0.994, 0.975,
  0.993, 1.009, 1.000 and 0.957. No frame mean shift exceeded one
  estimated standard error. A concurrent build rules out timing claims.
- Interactive spectral walks keep absolute power in the grid, use it
  to allocate more draws to nearby lamps in the dark, and keep the
  relative key and sky shares. Explicit `lights` programs still set
  the family mixture. Reference walks skip this allocation. At high
  gain the RR input guard allows two more stops on ordinary surfaces.
  The signed linear estimator and the offline image bypass that guard.
- At 640 × 360 to 960 × 540 on the 4506-face pier replay, gain 128,
  the candidate reduced one-stop changes during a turn from 59.4 to
  41.2 per million pixels and bright ones from 34.5 to 19.5. Still
  mean absolute change rose from 0.00225 to 0.00349 stops, with
  1.6 versus 1.9 jumps per million. The input to this diagnostic is
  log2(0.02 + gain × positive Y). It includes disocclusions and real
  shading changes. Two- and four-candidate resampling raised the
  still jump count above 100 per million and were left out.

### 2026-12-20 — The low channel in the courtyard

- Verified the spectral light grid in a fresh Sodium 0.8.15 instance.
  Both game captures had 2033 sections and 4506 emitting faces. The
  quad count differed by one. In the central 14% of the deck, between
  53% and 85% of the frame height, mean reconstructed linear Y at night
  changed from 0.000505 to 0.002118. Automatic gain changed from 128
  to 60.74. Daylight Y in the same region was 0.02329 and 0.02335.
  Replaying one frozen night capture at gain 128 for 192 frames without
  the precipitation overlay yielded 0.000548 and 0.002005 with RR, and
  0.002103 with the new walk and OptiX. The shaded post remains dimmer
  with RR (0.000104 vs 0.000148). The close-up still needs work.
- Added a [three-step terrain response](daylight.md#drainage-on-wet-blocks).
  Storage is computed once per wet terrain map, separately from the
  storm clock. A double-precision NumPy edge solver and the packaged
  CUDA gather agreed exactly on 1,382,406 quantized values, including
  the halo around partial tiles. Isolated CUDA event timings on the RTX
  5060 Laptop, median of nine batches of 96 launches, forward and reverse
  order: 384² 0.0211/0.0231 ms, 192² 0.0107/0.0114 ms, 640²
  0.0535/0.0536 ms, 1024² 0.1275/0.1275 ms. Excludes surface upload,
  initial linking, host preparation, and shading.
- The [courtyard](testing.md#terraced-rain-courtyard) isolates an exposed
  channel, a pool rim and covered andesite. Replayed frozen scenes at
  1152 × 648, DLSS Quality, 176 frames and the captured gain. Absolute
  dry-control luminance differences were zero. After the shower, wetness
  0.768, linear Y in a patch of the raised left edge fell to 0.791 of
  the uniform-film result. The low channel retained its reflections.
- Three [pack stages](extensions.md#weather-stages) let a pack control
  the film after the dry material, particle radiance before pane tint
  and the shutter footprint. The stage mask is now 64 bits across Java,
  JNI, host validation and OptiX specialization. The top bit marks the
  need for an immutable post image. Archives keep the same opcodes,
  stage numbers, version and word limit.

### 2026-12-20 · Linked post effects

Moved composite dependency selection and uniform state out of ShaderPost.
Walk the linked stages backwards, accounting for declared outputs of failed
stages and the scene texture independently from the presentation target.
Depth-free tails can still run. Generate the requested mip levels on capture,
clear and buffer flips. Reject incompatible sampler types and bounded invalid
output indices before allocating frame targets. Retain the captured moon
phase and use residual wetness while tracing. The first frame uses its own
view as history. Reuse uniform backing arrays across frames.

Both hidden NVIDIA GL profiles passed the pixel, state and pinned output
tests. Forward simulation agreed on 16,384 randomized depth and clearing
choices. The linked selection signature now includes the output attachment.
Existing styled cinema receipts require a new take because the interpretation
of an unchanged shader pack can change. Unstyled receipts are unaffected.

### 2026-12-20 · Replay exposure

Headless preview and sequence can now hold a captured or explicit gain, or
return to metering. LiveTimingTest checks the CSV for both a dive recording
and a still. The courtyard test used the same captured terrain and 3,809
active light faces, 768 × 432 reconstructed to 1152 × 648. All 178 draws
(including warmup) in each run used gain 10.25. With drizzle.sgi the mean
reconstructed linear luminance ratio was 0.588 on the left exposed edge,
0.983 in the channel and 1.005 under the eave. This comparison includes
the pack's streak changes and one temporally reconstructed frame per case.
It is a visual integration check, not an isolated film reflectance test.

### 2026-12-20 · Adaptive estimates, dispatch and restart

Use centred colour and tile moments and a weighted recurrence for photon estimates.
Account for each reconnected sample after both splat images have been folded.
A 16,384-sample test at 8192 ± 0.5 gave variance 0.250000417 against 0.25 in
double precision. The previous raw-moment subtraction gave zero.

The scheduler keeps the PT prefix lists, counts and reconnection map until a
decision changes. It rebuilds by stable counting in at most eight sample bins.
A standalone CPU microbenchmark on mixed synthetic 3840 × 2160 maps measured
1.074 → 0.230 ms to rebuild, and 1.157 → 0.002 ms when the map was unchanged.
This excludes the iteration's per-tile statistics, uploads, rays and film work.
The forced-sampling report now reflects the launch count. Changed film dimensions,
changed merging policy and restored checkpoints start fresh measurements even when
the tile grid matches. Allocation and launch timing now live in separate units.

The lifecycle test passed in 264.68 s including cold OptiX loading on the RTX 5060
Laptop. The final pass reconnected 98.06% of samples with three samples per pixel.
This build keeps pseudorandom samples within adaptive iterations. An experimental
four-sample camera scramble reduced median absolute Y variance but had unstable
independent-scale error in water and did not improve every photon test.

### 2026-12-20 — First Adaptive frame

- Separated OptiX module construction and pipeline publication in
  `native/optix_programs.cpp` from context, texture and program-image
  ownership in `renderer.cpp`. Live compilation and offline linking
  share the context guard. At most one additional offline link runs
  beside the render thread. Only the owner uploads SBT records. Failed
  overlap joins the worker and retries missing programs serially.
- The two longest links can run together on a cold Adaptive request.
  If the largest pair exceeds the budget, try VCM and Adaptive Tiles
  alone. Require eight logical processors and both physical and commit
  headroom in the automatic Windows policy. The input-size check is
  a heuristic for transient driver working storage. An explicit
  `SPECTRALGI_COMPILER_JOBS=1` keeps serial links. Use `2` only on a
  dedicated host with adequate capacity.
- Measured the two-job path on a 24-thread system with 32 GiB RAM,
  an RTX 5060 Laptop GPU, driver 621.47 and OptiX 8.1. Loaded a synthetic
  128 × 72 lake with dispersion, then rendered 23 Adaptive iterations.
  Used a new local OptiX cache per cold process and the same device
  programs and seed. Serial / two / two / serial begin times were
  273.100 / 149.353 / 138.617 / 232.497 s. Mean waiting time fell 43%.
  Peak process working set was 5.45 / 7.25 / 7.32 / 5.45 GiB. Maximum
  sampled private sizes were 6.15 and 8.15 GiB. On a populated cache
  the same order took 138 / 108 / 105 / 133 ms. All eight runs summed
  to 82992.4408765 linear RGB units. This measures program preparation,
  independent of steady-state rendering. The automated reuse test fixes
  the estimator mix to remove timing decisions from its assertions.

### 2026-12-20 — Water segments and the solar image

- An isolated photon diagnostic attributed 91% of raw luminance variance
  in a view over open water to volume merging at random collisions.
  Estimate the same paths by integrating caustic photons along eligible
  water segments before drawing another free flight. Weight the six
  systematic slice queries by their reciprocal inclusion probability.
  Use the current spectral packet for secondary segments. A reconnected
  path still uses point merging because its throughput depends on the
  shared scattering vertex. Preserve the separate direct-camera and
  surface-connection ownership rules.
- A moving-boat shot had a separate outlier. One air-side primary
  reflection hit the sun for a luminance of 169510 before averaging.
  Split this camera choice in Adaptive, apply Fresnel per lane and keep
  the reflected contribution on the original film independently of
  any transmitted wavelength splats. At every reverse root the density
  uses the actual transmission probability. Physical transmission still
  uses one minus the Fresnel reflectance.
- In the flat pool (`CameraGlintTest`, 32 × 32, six image iterations)
  the old merged camera ratio ranged from 0.00000003 to 0.50017551
  at an expected 0.02042566. The new range was 0.02042569–0.02042572.
  Without merging the mean was 0.02042568. With water dispersion the
  two means were 0.02050341 and 0.02050998, including reconnection.
  Adaptive startup, resize and resume, recording replay and both cinema
  integrator configurations passed on the packaged mod.
- Moved shot parsing and video publication out of `Film.java`. The
  decoder test read four RGB frames with the expected row order. All
  26 checked-in shots parsed. A short input, changed dimensions, extra
  frames or an unavailable binary fail the encoder test cases without
  replacing a previous completed take.

### Directed live capture and spectral replay

- A batch used to keep trying to close Minecraft's disconnect screen
  after processing `quit`. Stop capture before scheduling the shutdown.
  Return the game clock to its owner and drain an in-progress encoder
  on external shutdown. On a fresh Sodium 0.8.15 coast world, all 96
  frames of a 24 fps take reached FFmpeg and the integrated server
  saved all dimensions with no further film exceptions.
- A shot can select its spectrum for the duration of one take. Preview,
  sequence and the game now share the live path flags. The per-frame
  transport column excludes RGB-only cache, reservoir and photon bits
  when a program requires the spectral walk. Headless preview accepts
  the game's bounce budget and dispersion setting.
- At 192 × 112 and 20 merged PT iterations with two samples each,
  16 paired seeds, secondary water beams changed luminance variance
  by factors 0.824 (high ocean), 0.818 (submerged) and 1.000 (aquarium).
  The camera glint split with dispersion changed it by 0.062 and 0.506
  on two boat views. In the first view the paired whole-frame luminance
  difference was +18.8% with a 14.1% standard error. Absolute energy
  in that view needs many more samples.

### 2026-12-20 — Checkpoints of a moving camera

- Capture a numbered snapshot after rendering the requested frame and
  before moving the camera. Negative pre-roll times keep the warm view.
  The independent directed capture test caught an error of 0.01075 blocks
  at frame 6 of a moving boat shot. In a new 96-frame take the corresponding
  error was 0.000146, with 0.000003 at frame 0 and 0.000587 at frame 95.
  The CSV prints coordinates to three decimals. All four snapshots passed.
- With an empty driver cache the director waited for the requested
  monochromatic transmission program before recording. Parking the hidden
  thread during loading cut raster loops from over 40,000 per wait to
  2,731 and 4,847. The 96 frames at 1600 × 900, DLSS Quality, full
  wavelength transport and five bounces all reported 1037. GPU times
  were 70.16 / 75.35 ms at p50 / p95. FFprobe decoded all 96 at 24 fps.
  This is a directed capture. It does not run in real time at that rate.
  Cold module loading took 39.2 and 69.0 s before the shot. Unscripted
  play may still start with the inline transmission path.

### Live display and terrain preparation

- Store the effective camera medium, exposure, distance tiers and display
  settings together on successful presentation. A 256-pixel probe inside
  a hull, below it, then back inside reported 256, 0 and 256 pixels with
  the test terrain fog. The water path handles its own extinction. The
  daylight readback matched the shader to one 8-bit step on 2,048 pixels
  on each OpenGL test path.
- Replay of a static air view used full wavelength transport, five bounces,
  gain 1.6247643 and 1067 × 600 to 1600 × 900. With a fresh DLSS history,
  20 warmup and 48 measured frames, mean displayed luma was 72.34 under
  the default look, 78.87 with recorded fog only, 81.21 with daylight only
  and 87.52 with both. The game frame measured 86.70. Mean absolute RGB
  errors in byte values were 16.67, 10.21, 10.79 and 5.21 respectively.
  Raster layers and reconstruction history can still differ.
- In a second take the local pack reloaded between shots. Two pairs of
  lamps used the same texture and separate 2450 K and 8500 K spectra.
  49 frames with 4,520 active light faces and exposure 70 measured 53.86 /
  57.08 ms GPU p50 / p95. Headless replay of frame 24 restored the
  illuminant stage. The offline photo used 320 adaptive iterations with
  OIDN at 1280 × 720. Its internal relative MSE estimate was 0.01684.
- In two fresh copies of the same coast save, the largest off-screen
  submission batch with Sodium 0.8.15 took 34.4 s for 1,623 sections at
  normal budgets and 8.0 s for 1,662 during accelerated settling. Setup
  to pre-roll took 74 and 16 seconds. Both reached 1,770 resident sections,
  1,683 in the snapshot. The quad counts differed by 139 of about 1.4 M
  and the water moved during loading. This was a startup check, one run
  per setting. GPU median during the take was 62.39 and 62.91 ms.

### 2026-12-20 — Spectral readout on airborne particles

- Pass the unoffset site, normal and direction of each selected lamp to
  the same illuminant hook as an ordinary path. The key and environment
  keep their own atmosphere and detector. The geometric proposal and
  visibility tests remain in RGB. Live spectral frames use one lamp
  visibility sample per particle, stills eight. The earlier check for an
  offline parameter pointer misclassified live wavelength frames.
- Develop signed detector primaries before the precipitation stage and
  the RGB window tint. The neutral floor goes through the detector too.
  A direct request for a weather layer works before any transport pass.
  The shutter remains an independently developed near-field approximation.
- For a flat X-only detector and an area light, changing the wavelength
  proposal to 0.5 plus a 4000 K blackbody gave rain and snow signal
  ratios of 0.96295 and 0.94570 with independently drawn camera packets.
  Ordered strata over a separate readout CDF gave 1.00001 and 1.00000 in
  the same frames. This is a fixture result. Exact sub-nm spectra still
  require testing with the intended source. No extra allocation or
  change to transport ticket probabilities. The live test checked 29,898
  nonzero pixels, the blind detector and signed-green readout before post.

### 2026-12-20 — Timber and the camera operator

- A directional fibre term now follows the UVs of planks and stripped
  timber. Store the fraction and an octahedral direction in the existing
  layer word. Use a 126-unit octahedral half-range so both 1/2 and 1/3
  slopes survive quantisation exactly. The sampled cone and the evaluated
  density both fold at the ends of the projected disk. The native test
  measured a peak white furnace return of 0.99409, maximum absolute
  reciprocity error of 0.000010 and maximum sampling error of 0.00723.
  With one rotated texture, the GPU ray API measured 0.08679 and 0.02041.
  See [the material model](materials.md) and [a pack](../examples/packs/timber.sgi).
- A locked-exposure replay of a timber pier compared the same material
  with and without the fibre term. In 8-bit display codes, mean channel
  differences on planks, a transverse beam and a post were +22.34, −5.60
  and −8.93. The sky crop was unchanged. These were different directions
  on one test pier at exposure 0.62607, not general brightness targets.
- On a fresh coast save the first teleport waited 39.948 seconds for
  the destination and neighbourhood, including module startup. A script
  that previously placed no props built the full pier on its first try.
  In-game full spectral DLSS Quality, 1067 × 600 to 1600 × 900 on the
  5060 Laptop, took 39.68/48.15 ms GPU median/p95 over 49 daytime frames
  at depth five, 38.14/44.95 over 81 wet twilight frames at depth six.
  These figures describe the two shots, not a paired speed comparison.
- The local spectator's floating head was present with all entities
  traced. The same camera now shows the unobstructed mountain, while
  switching to creative shows both player and held item. Floating blocks
  further up the sky were three old QA targets verified in the world.

### 2026-12-20 — Finite ice crystals and film queues

- The cloud phase can now come from the projected areas, reflection
  and internal paths of randomly oriented ice prisms. It shares the
  finite illumination cone, wavelength and observer paths with liquid
  droplets. See [daylight](daylight.md) and the [offline generator](../tools/spectrum/README.md).
  These are alternatives for one layer. Oriented arcs, polarisation,
  a separate high cirrus deck and mixed phases are outside this model.
- The compressed table regenerated byte for byte. Maximum relative
  errors were 0.414% at fit wavelengths, 0.603% at 94 intermediate
  wavelengths, 0.778% at 188 further test points and 0.864% on a
  second sequence. These measure representation and sampling errors
  against the model itself. The solar and lunar checks each passed all
  42 angular comparisons. The CPU/GPU finite-segment check gave 0.0318
  for ice and 0.0316 for liquid.
- With a fixed sunward snapshot, DLSS Quality 1067 × 600 to 1600 × 900,
  full wavelength walk and exposure 0.87325, sample the sky above 13°
  elevation in a ±0.1° band at 21.85° from the sun. Mean red minus blue
  in 8-bit display codes was −15.7 for 10 µm drops, −19.9 for rough
  ice, +13.8 for 25% smooth and +76.4 for 100% smooth. At 22.4° it
  was negative for all four. Also checked the 22° and 46° rings on a
  32 spp GPU path still at 35% and lunar shots in the game.
- With the window hidden, the director had been loading the defaults in
  the gap between two spectral shots. That added 38.427 s on a cold
  OptiX cache. Keep synchronising terrain, skip live draws while waiting
  and during setup. The first shot compiled in 39.660 s and the second
  entered setup in the same second the first finished. A third shot
  using default RGB did load the other modules (36.904 s). The three
  takes recorded 73, 61, 37 frames with transport words 1037, 1037, 911.
- On a fresh QA world the block scout now respects the radius in all
  directions. The stone query examined 27 positions instead of 197461.
  Verified nearest oak, moss and air, radii zero and one, and the full
  24405-position sphere.

### 2026-12-20 — Bringing the height profile to live transport

- A game camera or a snapshot can carry a height profile. The existing
  analytic inverse and optical depth are shared by both live walks, the
  offline integrators and visibility queries. RGB free flight races haze
  against the layer. Deterministic glass and water starts, reused GI and
  shadow rays also include the layer survival. The RGB pool spray overlay
  is still approximate. The spectral walk races all the participating media.
- The optional wire extension uses versions 3 and 4, for a layer alone or
  a layer following the local precipitation field. Existing streams keep
  their offsets. A positive render-job override replaces the recorded
  profile. An explicit CLI removal edits the snapshot first. The profile
  is also available to the film director and the weather track.
- Beam check at density 0.24, base 1 and falloff 3, vertical through the
  full profile. RGB 0.382429, packet 0.381935, unscattered prediction
  0.382921. Visibility for captured, overridden and disabled volumes was
  0.3860863, 0.741213 and 1. The same timber shot at 400×226, 12 spp gave
  byte-identical EXR for capture vs override and clear vs explicit removal.
- A linear mix of sky after transport erased the foreground at the edge
  of a capture. A black wall 550 blocks away, beyond the last 500-block
  column, measured 0.912 in green regardless of the height fog. In a
  volume choose the camera endpoint before free flight. The geometry
  remains visible to other rays. At density 0.018 and a two-block falloff,
  moving that wall to the rear gave 1.6803 vs 1.7003 in RGB, 1.7021 vs
  1.7015 in the packet walk. With no fog both paths stayed at 0.9121.
  Covered by AerialTest. A distant partial fade is stochastic with fog.
- The source compiler keeps existing postfix streams. When eight live
  values no longer suffice it finds the shortest program for each subtree
  with one to eight available stack positions. Commutative operations can
  exchange arguments. A nontrivial vector permutation restores the original
  channels with one counted swizzle. The stage limit, packed program, native
  verifier and evaluation stacks do not change.

### 2026-12-20 — Interior vertices at a shared edge

- A 0.00015 lower ray bound let light leave a closed, unlit room when
  a collision was closer to the wall. Reducing the bound to 1e-8 fixed
  most of the leaks at the origin. At (1024,1024,1024), however, 8 RGB,
  9 packet and 11 offline pixels out of 3456 still lit up at 256 samples.
  Rounded phase vertices and edge hits could lie exactly on the other
  face. Lower the travel by one float step and round each tangent
  coordinate toward the incoming point. Apply this on all three axes for
  a collision, including equiangular samples. Surface spawning still uses
  the outgoing hemisphere. No assumption about block or texture pitch.
- With a sun outside and a black sky, all three channels measured zero
  at every pixel of the closed room at offsets 0, 1024 and -1024 in
  LiveFogTest. Live 128 frames, GPU photo 256 spp, Embree 96 spp. With
  a lamp, mean green 0.151741 RGB, 0.151801 packet, 0.152146 GPU photo,
  0.151571 Embree. The host unit test covers 240000 near-contact points.
  Nearest rounding put 147092 on the wall. All survived directed rounding.

### Local droplet volumes and recorded fog

A camera may contain up to 128 smooth ellipsoids. A new optional record
follows the other weather data and precedes the graphics program. Older
scenes without volumes keep their previous layout. The C++ reader uses
the same variant and count rules for captures and ray sessions. The
volumes share analytic chord integration, first-collision sampling and
the stackless acceleration structure with waterfall spray. There is no
dependency on a waterfall, surface waves or precipitation. The fast RGB
implementation initially used a single lighting estimate at the optical
centroid. Full spectral transport samples paths within the field.

The public list is immutable. World-space CLI edits subtract the recording
origin in double precision. During playback the shutter tracks equal-size
lists by index, accounts for the changing scene origin and holds a jumping
element. The command-line tools, film control and example are documented in
[extensions](extensions.md). The Spring Mist mod only imports the public API
and Java classes.

* `FogVolumeTest` checks weather record versions, counts, corruption and
  archive edits. `HeightFogTest` compares transmittance, event distribution
  and overlapping droplets with and without a height layer. On the RTX
  laptop the two-cloud transmittance was 0.330718 and 0.240151 with the
  added layer. Maximum sampled CDF error was 0.002288.
* The diameter test in `LiveFogTest` expects 0.408199 from Beer’s law.
  Measured direct light divided by the clear beam was 0.408264 in fast
  RGB, 0.408810 in live spectral, 0.408601 in GPU photo and 0.409421 on
  CPU. This compares attenuation in a narrow cone, not the entire image.
* Three separate 121-frame live spectral takes used Sodium 0.8.15 at
  1440×810 (960×540 input, five bounces, DLSS RR). The sunlit interior
  combined a scripted volume with nine from Spring Mist. Two night takes
  kept the nine. Reloads recovered those counts, distinct moving centres
  and a fixed scripted position at origin (1024,1024). Baking without
  them produced an empty list. A second bake restored two world points.

### Droplet transport and nearby lamps

A lamp just outside a dark camera frame used to contribute zero to
RGB mist. A single lighting estimate also put overlapping banks at the
same distance. The RGB walk now competes the actual droplets, the
height layer and the homogeneous channel. The first collision selects
the phase function. This applies to indirect and reflected paths as
well. Shadow rays carry the product of the three transmittances.

At a smooth camera interface the direct starts already carry the
unscattered beam. When the scattering optical depth before it is
achromatic, draw a companion with probability `q` and account for
`a/q`, where `a = 1 - exp(-tau)`. Draw its first optical budget as
`-log(1-u*a)`. A layer miss consumes its optical depth, then the
first overlapping kernels consume theirs in turn. After the first
success, race the remaining kernels normally up to that event. This
samples the nearest marked collision conditional on at least one.
The channel-dependent case keeps a full free flight.

* The [probe](../tests/native/probe.cpp) checks four extinction scales
  with 524,288 draws each. Largest absolute error in cumulative probability
  including the identity of the winning field was 0.00129.
* At 640×360 with DLSS Quality and flags 911 a view from a wooden
  landing used seven overlapping banks. Comparing the conditional
  companion against the ordinary RGB free flight in the same 202×62
  rectangle, eight-frame RGB variance ratios were 0.754 in dense mist
  and 0.583 at 19% density (384 frames per pass). The respective mean
  brightness ratios were 1.007 and 1.022. These are local display
  comparisons in a static view.

The offline camera now reuses the walk's actual first intersection
for equiangular distance sampling. Its segment covers the occupied
intervals, including droplets. Phase sampling, ordinary lamp sampling
and the extra distance sample use matching marked densities. A daylight
pilot in the droplets can skip the extra sample. The directional source
disk for light paths includes mist outside the geometry bounds.

A 224×126 PT comparison with eight 225 ms batches per variant and scene
used A/B then B/A with the new camera kernels. In the lantern plume
GPU time times relative RGB variance had ratios 0.865 and 0.864.
Iterations there cost 10–12% more. A second lamp view gave 0.983 and
0.980. In daylight with the same plume the ratios were 0.992 and 1.021.
A single setting cannot promise the same savings in every room.

### Reflections seen through local mist

The RGB reference walk can aim at water from the first two air
collisions. It uses the projected elevation survey, an elliptical
distribution of slopes and the actual traced Fresnel event. A second
proposal looks back through the sun's refracted image from a scattering
event or a rough floor under water. Both use full proposal correction.
The former phase or BSDF density remains in the complementary MIS
weight. A sample in the predicted cone may hit a dry shoreline.

* The [mirror scene](../tests/MistMirrorTest.java) measures the
  first-order reflected contribution beneath an opaque roof. The
  two measured to predicted ratios were 1.018 and 0.994 in airTransport2.
  The open beam alone could not light the camera through the roof.
* See the [lake comparison](live-spectrum.md) for the two proposals.
  Tests in conventional play found more noise in some views, so the
  RGB change is restricted to reference accumulation with direct
  light sampling enabled. No highlight cap was added.

### Fine snow and surface optics

A moving precipitation field masks both wetting and [surface snow](daylight.md#surface-snow).
Keep two analytically integrated quantities, water equivalent and
excess ice area. A skipped frame cannot rejuvenate old grains. Drift,
slope and shelter reuse the survey of surface columns. A differential
of the patch function provides surface relief in world coordinates.
The packed lobe tag distinguishes a [finite scattering layer](materials.md#powder-on-a-substrate)
from the wood tangent, sheen and through fraction without widening the
BSDF. A new [pack example](../examples/packs/footpath.sgi) clears a path.

* In the host sweep maximum absolute error was 1.26e-6 against the
  independent finite-layer calculation and 4.77e-7 when combining two
  half layers. Removing the RGB proxy recovered the backing within
  9.17e-5 including the thickest cases.
* On a uniform neutral court the green film mean was 0.235344 bare,
  0.664055 at 1.1 mm and 80 µm, and 0.389907 at 1.1 mm and 440 µm.
  CPU with 80 µm gave 0.663499. A raised roof gave 0.091191 with and
  without snow. A dry field, all-rain field and a zero-mass pack all
  recovered the bare mean. This measures transport on a flat test
  receiver. It does not validate the regional mass clock against a storm.
* Camera versions 9–16 carry the two extra parameters. A full climate
  table, height layer, 128 local banks, ice and the maximum pack fit in
  9474 floats. The v8 payload still occupies 9472. Reading a recorded
  layer requires a renderer aware of the new weather mask.

### A live edit while the driver is linking a program

On the Sodium 0.8.15 boathouse test a local pack initially supplied only
clouds. Adding a snow stage took 69.6 s to link with the old scheduling.
The director waited through 4890 raster frames. The new
[pack state](../src/main/java/dev/spectralgi/LivePack.java) remembers
the last file that reached the composite. While linking a change, apply
it to the new provider results and lens if the stage layout still
matches. A new file is accepted only after presentation. There is no
fallback within a reference accumulation.

The same save with a warm cloud program spent 115 ms at startup.
Switching to a cold combination of cloud, grain and snow took 65.9 s.
During the switch 1991 frames completed with tracing and none reverted
to raster. The film clock waited. Its subsequent 85 frames had a 35.93
ms GPU median at 960×540 internally, 1440×810 DLSS Quality, flags 1037
and five bounces. The frame-24 snapshot held all three stages.
The cold masks differ, so these are checks of continuity, not of compile
speed. Keeping the old program running also occupies the GPU.

A separate error in generated vanilla maps assigned the transmission of
a thin plant to a grass block with opaque soil. This prevented the
surface coating on 46,551 horizontal grass faces in one capture.
After separating the two types the next capture contained 46,550
horizontal grass faces, all in the porosity interval. Tall grass and
fern sheets still transmit. Previously recorded maps retain their values.

### Optical coating in a ray query and on a canopy

A neutral card with a bare response of 0.191202 and a layer of 8 mm
at 2000 µm returned 0.493029 at every tested wavelength in geometry
queries. The query description was missing the layer field. The fixed
path returned 0.492952, 0.490506, 0.485537 and 0.462923 at 470, 620, 700
and 810 nm. An independent free-slab composition in
[SnowQueryTest](../tests/SnowQueryTest.java) checks the API and the
angular scattering values for plain and measured foliage.

A transmitting leaf now intercepts powder on exposed upper faces.
The shader uses the bare measured transmission ratio and all returns
between the layer and backing. Over the 190 nonzero LabPBR transmission
codes, peak flux error against the double-precision composition at the
decoded thickness was 2.55e-7. Encoding changed the nonabsorbing black
backing's return by at most 3.47e-5 in that sweep. The [host test](../tests/native/leaf.cpp)
also compares all five RGB profiles to the nonabsorbing limit.

A high eave now shares the edge of the neighbouring deposit with
sheltered points. In the synthetic cross-section the paired samples
sum to the open-column value under four winds. A one-block step
receives nothing from its neighbour. The shape of this fringe and the
inclination dependence on foliage are appearance controls.

### Sparse reflections and bright primary pixels

The [transport measurements](transport-validation.md#local-mist-above-sunlit-waves)
separate a seven-bank reflection from a directly visible disc.
In air the reflected footprint uses a signed distance to the water and
a reflection boundary condition. A wind-oriented distribution covers
other crests. The two proposals retain the original phase or BSDF
support and use the density of their mixture. Reference RGB also keeps
all channels after a smooth reflection selected via a provisional
wavelength. A larger angular grid, removing the limit of two air
scatters in the RGB guide and running the local solver in reconstructed
play gave little or inconsistent benefit.

The independent GPU camera tile splits out the contribution with a
clear line of sight from the pupil to a small solar or lunar disc.
Use the same filter, shift, lens, spectral mapping and transmittance as
the walk. Replace only a primary miss's direct term. A hit on glass,
even a straight film, stays with the existing path. A separately
scrambled sample sequence spends 2, 4, 8 or 32 tests per sample near
the projection, depending on angular size. The normal sample count
still tracks complete camera paths. Outside the selected pixels, in a
medium, for a large disc or with an active firefly clamp, the original
estimator remains in charge.

### Local submerged air and primary reflections

- Added an optional [submerged scattering field](water.md#submerged-air)
  for falls, wakes and authored sources. Air droplets and underwater
  bubbles have separate extinction structures. The active medium
  selects the appropriate one. Include the density in finite segment
  transport, light connections, camera splitting, spectral replay and
  photon merging. The [analytic tests](transport-validation.md#scattering-below-waterfalls-and-boats)
  cover the selected phase, collision and transmission. Keep the full
  distribution under ray-query replay, including the narrow diffraction
  peak near zero.
- Versions 17–32 of the variable weather record add bubble sources in
  front of the air volumes. Versions 1–16 retain their lengths and
  ordering. The common layout helper handles a trailing graphics program.
  Camera interpolation treats a missing automatic source as zero. The
  21-column [track](camera.md#weather-tracks) can direct both strengths.
- A five-block waterfall in a disposable Sodium 0.8.15 world revealed
  a row of bright spots when viewed underwater in afternoon light.
  Approximate the core by two nodes per metre and conserve its
  integrated extinction as the column stretches. Separate nearby
  ellipsoids now reproduce the rising and spreading component.
- Restrict the expensive projected reflection proposal to scattering in
  the air. At opaque receivers the simpler wind ellipse gave similar
  variance. Neither approximation replaces the water geometry.

### Compact volume inversion and material overrides

- The mist and submerged air samplers now fold the chord about its
  midpoint. The optical depth near a tip vanishes cubically. Fit the
  inverse in cube-root coordinates at six Chebyshev nodes and correct
  once with the exact integral over the clipped interval. Subtract
  optical depths before dividing by the peak on the far side. The
  earlier 19 bisections could lose a tip to cancellation. In the
  production host build 40,000 random and short chords at five depths
  had maximum position error 2.60e-7 radii against independent Gaussian
  quadrature. A full chord remained strictly ordered over 2^20 steps.
- Added [sprite-level diffusion profiles](materials.md#custom-diffusion-profiles).
  The material word carries the three scales, weight and mask flag.
  The full word is the chart key. The same radial proposal and wavelength
  correction apply to the new profiles. A zero weight avoids building
  the chart. Material overrides do not change the record size or the
  representation of built-in and LabPBR diffusion.
- [FrameBlocks](extensions.md#query-loaded-blocks) shares a palette
  search with the film director. A callback can read a block or the
  nearest examples of a block type. Keep the result and invalidate
  the view on return, including after a provider fails. The default
  method forwards to providers compiled with the earlier API.
- Moved location scouting out of Film. The surface and floor maps
  visit only loaded columns and bound their output area. An underground
  hall can have its ceiling above the search limit for floors. Its key
  now holds the full coordinates of the eight-block cell. A regression
  covers two layers 2,048 blocks apart and negative coordinates.

### Shared wavelengths and photo control

- A white lamp seen through a frosted sheet exposed a frame-wide colour
  error. With 128 iterations, seed 211 and default spectral splitting,
  VCM returned 0.182380 green versus 0.172357 in path tracing. Sampling
  only the old sequence with a flat incident spectrum reproduced a
  5.97% excess in green. Photon passes now use the [ordered integer
  intervals](validation.md#checks-and-limits). Non-merging Adaptive
  still uses an independent counter stream. Both devices share the host
  order while retaining different shifts and separate resume indices.
- Repeated the 48 × 32 fixture at 64, 128, 256 and 512 passes with
  seeds 211, 1, 23, 42, 53, 123, 777, 1207, 5021 and 7777. Each
  comparison used PT with the same seed and sample count. At 128 passes
  the between-seed VCM coefficient of variation for green fell from
  11.64% to 1.55%. The relative RMS differences to finite PT for RGB
  went from (10.85%, 12.36%, 10.93%) to (1.65%, 1.67%, 1.97%).
  At 512 passes the three differences were below 0.83%. The recorded
  PT averages were unchanged. The original failing ratio is now 1.01395.
- A private queue stop flag no longer pauses an unrelated caller.
  The old checkpoint test still tried to set it via reflection and
  kept rendering. Added a per-call pause signal. Checkpoints use the
  first positive result and never re-poll a consumed edge. Both
  [tests](testing.md#pausing-one-still) now use this interface.

### Independent reconstruction sessions

- The live and offline JNI owners have different locks. Previously the
  bridge held one global NGX feature and parameter map. A cinema frame
  replaced the live feature and closing cinema disabled reconstruction
  in the game. Reproduced with two 960 × 540 outputs in one JVM.
- The bridge now exposes a versioned C table. Each renderer owns its
  feature, stream, messages and capability parameters. Both retain the
  same SDK initialization on a shared CUDA primary context. Serialize
  SDK entry and release the runtime after the final owner closes. A
  different CUDA context receives an explicit availability error.
  See the concurrency requirement in the [NGX API header](https://github.com/NVIDIA/DLSS/blob/main/include/nvsdk_ngx.h).
- After the fix, a live camera stayed at (0.500, 0.200, 0.070) linear
  RGB across cinema closure. With concurrent calls, the cinema test
  returned (0.060, 0.180, 0.538) and retained those values after live
  closure. Resize and disable release the old feature and input arrays.
- Extracted the CUDA resource owners into `gpu_resources.h`. A failed
  event record now prevents reuse of a pinned transfer slot until its
  stream drains. The host build checks for the new bridge entry point.

### Block queries and real diffusion charts

- Ran 13 scripted takes in a separate Fabric 1.21.1 world with Sodium
  0.8.15. Loaded a version 1 spring-mist jar and version 2 mineral and
  bubble-column providers together. The block probe distinguished a
  lit lantern (15), loaded air, an unknown ID, out-of-range height and
  an unloaded chunk. Both an expired handle and a read from a second
  thread failed as required.
- Changed two sand blocks below four blocks of still water to soul sand
  and magma. The probe agreed with Film on eight bubble-column blocks,
  four in each direction. Four saved cameras (before, after, after from
  the side, restored sand) retained 0, 16, 16 and 0 submerged volumes.
  All four retained nine independent fog volumes. This checks the
  provider's five-tick refresh and the recording path. In an enclosed
  11 × 11 room with six air blocks, the radius-five cave survey found
  81 accessible floor cells and six blocks of clearance.
- Captured 12 honeycomb, 12 quartz and 12 calcite tiles under a
  straight noon shadow with the [mineral example](../examples/mineral-light).
  Checked the raw film of eight independent 32-sample PT runs at
  576 × 324. At x=283..286 just inside the shadow, the mean linear
  red in honeycomb went from 0.1435 to 1.0896. Quartz blue went from
  0.2665 to 1.1191. The raw film starts at the bottom, so the
  corresponding y ranges are 231..283 and 135..187. The lit controls
  at x=290..293 went from 3.1392 to 2.1812 and from 4.9619 to 2.6583.
  These are directional measurements. The source lies near the
  specular direction. A shadow-edge test alone cannot establish
  hemispherical energy conservation.
- Replaced separately allocated edge records with a flat table of
  owner references. A hash match rechecks the original integer grid
  coordinates, including after an ambiguous seam has been blocked.
  If only the instance IDs or common origin changed, verify the
  ordered geometry and reuse its adjacency and opposite faces.
- A 128 × 128 sheet with 8,332 snow, 8,192 packed ice and 56 blue ice
  blocks yielded 33,412 chart faces and 66,534 links. The median CPU
  builder time across four alternating orders fell from 9.25 to 2.52 ms
  on a Core Ultra 9 290HX Plus. Changed IDs took 0.29 ms and a common
  origin shift 0.33 ms. Compared the full tables with the prior builder.
  Timing excludes mesh extraction, upload, tracing and presentation.

### Wavelength matching in non-merging Adaptive

- In the 48 × 32 rough dielectric coupon, two frames at 128 iterations
  could differ strongly in average colour even when individual surfaces
  looked smooth. With a single packet across all bidirectional paths,
  switching one tile from path tracing to bidirectional changed the
  degree of spectral correlation of its pixels.
- The connection table already pairs a camera path with a light path
  by index. Both now reconstruct a packet from the seed, iteration and
  that same index. Light tracing splats RGB and can carry independent
  packets. Merging still needs all photons and receivers in a pass to
  agree. The host probe checks both cases and conditions on the
  previous packet to exercise the scheduler's selection rule.
- Compared ten identical seeds in each build. At 128 launches with
  bidirectional forced, the coefficients of variation of frame-average
  linear RGB changed from 19.56%, 19.92%, 10.36% to 1.33%, 0.93%, 0.88%.
  With the automatic tile scheduler the corresponding figures changed
  from 5.77%, 3.74%, 5.19% to 0.68%, 0.60%, 0.72%. The latter comparison
  includes the scheduler's 20 initial measurement launches and later
  checkerboard probes. The scheduler can choose different estimators
  based on timing. These figures measure whole-frame colour stability
  across seeds, separate from the variance of an individual pixel.

### Photon packets with all lanes intact

- Two short non-dispersive GPU tests exposed errors after sorting the
  shared packets by hero colour. In VCM, green on the finite cloud plate
  was 0.48371 against 0.51097 at eight passes. Red behind five blocks of
  water was 0.84107 against the live packet reference 0.82173 at 96 passes.
- Compared a second fixed permutation in the standard full-packet case.
  The camera table alone improved the broad lamps but increased summed
  variance on 1 nm lines at 512 passes. Adding responses to a grid of
  1.25 nm lamps and the measured solar irradiance improved both sets.
  Only the host needs the extra 8 KiB table. Directions, per-lane weights,
  photon budgets and merge radii are unchanged. Custom proposals and
  jobs with dispersion continue to use the hero order.
- Compared 192 shifts in the GPU tests at the original pass counts.
  The cloud plate's frame-average RGB coefficients of variation fell
  from 2.70%, 2.80%, 3.98% to 1.72%, 1.75%, 2.07%. The corresponding
  red coefficients for plains and swamp water changed from 2.75% and
  2.36% to 0.86% and 0.74%. The original seeds gave 0.50756 green
  and 0.82367 red. See [validation](validation.md) for the trade-off
  on flat spectra and the exhaustive host checks.

### Surface reflection over a spatial diffusion profile

- In the mineral scene the lookup for a spatial jump replaced an entire
  local event, including the interface reflection. Re-enabling the lobe
  without changing the diffuse transport budget broke a white furnace
  at grazing angles. The interface is sampled locally. Diffuse transport
  across the chart includes directional entry and exit transmission
  and a symmetric normalisation (see [materials](materials.md)). The
  adjoint uses the same two boundaries. The live indirect estimate no
  longer inserts a second diffuse exit on a spatial event.
- In 3,920 equal-index surface evaluations, maximum absolute error was
  0.0000196. For a polished dielectric, 16,384 queries gave a conditional
  local reflection of 1.58416343 after the branch probability correction,
  matching a separate local BSDF query. The spatial component contributed
  zero for the black pigment. The finite emitter test in
  `RoughDiffuseTest -Dall=true` preserved 0.99297 to 1.00704 of the
  polished reflection across eleven live, CPU and offline GPU modes.
- Repeated the eight-seed mineral chart above. In the quartz shadow
  (x 283..286) the blue mean with spatial diffusion was 1.1158 ± 0.0101,
  originally 1.1191 ± 0.0107. The lit x 290..293 patch changed from
  2.6583 ± 0.0059 to 3.8493 ± 0.0113. Farther from the edge x 328..345
  changed from 3.1899 to 3.9029 (local 3.9676). The honeycomb shadow
  red was 1.0685 (local 0.1435) and calcite blue 0.7158 (local 0.2855).
  Errors here are standard errors across runs. A clipped display PNG
  masks much of the change in the lit area.

### Long photos outside Minecraft

- A 3840 × 2160 host buffer took a median 222.98 ms to measure and
  27.86 ms to preview. Fixed-budget headless photos log a first progress
  record and read metrics every 30 seconds, at an error-based stop and
  at publication. The in-game preview still updates every two seconds.
- Large checkpoints use ordered gzip members, with at most eight workers.
  On 96 MiB of repeated film data two serial writes took 3.72 and 3.76 s,
  versus 0.544 and 0.556 s with eight threads. The stream grew by 8,438
  bytes. Checked both directions of compatibility on five planes of a
  26.55 MB film, plus interrupted, short and failed output streams.
  Keep the last complete checkpoint until the layers and report have
  been published. The device-switch test injects a late failure and
  verifies the old bytes.
- Tested the serial runner on Windows by interrupting the parent while
  the renderer was active. The orphaned JVM held a second lock and
  accepted a pause request. Restarted at 20 of 256 samples and then
  ran a 48-sample second image. Compared to two fresh GPU path traces
  of the same pier and cabin at 768 × 432. Both final PNGs, seven EXRs
  per take and all five planes of the checkpoint were byte-identical.
  That comparison covers fixed-seed GPU path tracing. Adaptive timings
  and auxiliary CPU samples can differ on a restart.
- Export perspective camera keys in world coordinates from a capture.
  A single-shot camera track and an optional weather track share an
  explicit time in seconds. The runner fingerprints both. Reserve space
  for a full new take above the free-space floor and record actual
  output layer sizes for interrupted or externally truncated results.

### Weather film, fibre response and full-resolution crops

- All 242 checks passed on the frozen build after repairing photon packet
  order and Adaptive wavelength selection. This included the preceding
  rough glass, cloud segment and water tint failures, all estimator modes,
  Ray Reconstruction and the captured timber scene on the RTX 5060 Laptop.
- Found a mismatch of up to 0.998084 in a single lane of the CPU fibre
  response. Share the scalar factor across packet, scalar and connection
  evaluation. The probe now agrees on 12,096 lane comparisons.
- In a scan of 19,200 directions the normal-incidence Schlick fit used
  under a rain layer missed grazing transmission by up to 0.35777 in
  RGB and 0.36085 in spectral transport. With the two dielectric
  polarizations evaluated at the actual incidence and water index, the
  corresponding errors were below 0.000008 and 0.000010. The reflection
  sampler still uses a bounded proposal. Reweight against the full BSDF.
- Allow a film on a double-sided leaf cutout with a positive projected
  catchment area. Retain the dry reflection and transmission spectra,
  including opaque wavelengths. The five-species CPU scan with four
  film settings reached 0.717161 integrated energy and 0.0000012 maximum
  reciprocity error. These are bounds on this chart only.
- Added `Headless detail` for a small rectangle of a large camera film.
  Use absolute film coordinates, seed and pass indices. Compared two
  offset rectangles, including a right edge, with matching fixed-seed
  full frames at 1, 9 and 23 samples. GPU path tracing matched in linear
  floating point with a pinhole and with a finite lens. Test before
  compositing precipitation or filtering across a crop boundary.

### Live furniture and cameras

- The GPU wet-leaf comparison originally divided by zero at opaque
  wavelengths. Check that dry and wet throughput are zero there, then
  compare the supported bands with the two-interface transmission.
  Maximum ratio error 1.49e-7, largest attenuation 0.06494. The conductor
  chart also matched the texture and compact model encodings for all
  eight metals. GPU images compared exactly.
- Collect complete supported block-model draws and suppress only their
  traced primary replacements. Sign, banner and unsupported model layers
  remain with the game. Labels and overlays are outside this test.
  The first bell test found that the bell uses the terrain texture atlas
  even though its material selection belongs to the model. Retain the
  original UVs and assign the selected model finish first.
- Record furniture in a local frame at the block. A 145-frame travelling
  shot previously perturbed 97 coordinates at the middle checkpoint and
  85 at the last by up to 9.54e-7 blocks. Both counts became zero. Geometry
  updates logged across all sections fell from 139 to 36 on the pair of
  Sodium runs. Background terrain loading also contributes. GPU median
  24.20 to 24.00 ms and p95 25.97 to 26.80 ms on this pair give no
  compelling frame-rate result.
- Ran all eight cabinet takes on stock Fabric and Sodium 0.8.15 with
  1440 × 810 output, 960 × 540 internal and Balanced spectrum. Both
  passed ModelCaptureTest. The last position differed between clients
  by one float (1.19e-7 blocks), no UV, colour or material differences.
  At the live cap sequence 128, 16, 0, 128 every count matched the
  suppressed world draws. The photo captured 3,600 box quads. A separate
  take with a boat verified the `traced boats` selector.

### Independent camera stack

- All six path slots remain available. A child can drop the three
  secondary wavelengths and rescale the hero density at most once.
  Store the camera packet once and replay that operation on pop.
  Pack the selected lane and roulette state with the flags. Keep
  the full history in manifold, Adaptive, monolithic and CPU walks.
  The host layout test measured 564 bytes against 988 for the complete
  entries. The fixed GPU raygen reported 1952 bytes of live state,
  down from 2400. Attempts to peel the first path out of the loop did
  not give a reliable improvement.
- One RTX 5060 Laptop. Repeated ABBA, 1152 × 648, 28 whole passes
  per scene per run, independent PT with water dispersion. Each
  measurement is the average wall time in ms for a single pass after
  a warm-up pass. The columns average each pair of runs. Excludes
  module preparation, readback, grading and file output.

  | Saved scene | Original | Packed |
  | --- | ---: | ---: |
  | Pier with lamps | 118.43 | 114.18 |
  | Cabin in rain | 121.65 | 120.59 |
  | Cherry grove | 91.46 | 83.24 |
  | Submerged reef | 119.15 | 106.92 |
  | Sheltered room | 102.65 | 95.33 |
  | Timber | 83.58 | 81.58 |

  Sum of means dropped 5.5%. A further four views through a polygonal
  aperture with a programmable sensor at 800 × 450 dropped 5.0% on the
  same aggregate. The smaller individual changes are inside timing
  noise. Film, second moments, albedo, normals and motion had identical
  per-plane SHA-256 across builds for all ten pairs plus seven branch
  stress cases with forced camera splits or hero termination. The
  stress cases were correctness tests only.

### Graphics pack composition and unattended photos

- In a local pack the separator `---` starts another complete program
  with its own bindings. `GraphicsProgram.andThen` and the source
  compiler share the substitution and instruction limits. Storage,
  spectral requirements and post-image reads follow the resulting
  instructions. Overlays between providers retain replacement semantics.
  `Headless pack` checks sources and optionally writes the combined file.
  Temper, timber and blue hour together used 156/2016 words. The post
  stage used 53 instructions and all eight temporaries. Reloading that
  file gave the same fingerprint. CPU pixel tests covered linked
  neighbouring taps, stack pressure and curves.
- Stills and the cinema summary report the active program stages and
  a SHA-256 for the compiled program. The game log reports the local
  file at refresh. A provider can make the final set larger.
- Four independent 3840 × 2160, eight-sample path tracing pilots with
  water dispersion, OIDN, full EXRs and no saved film took 11.6, 11.9,
  12.5 and 8.7 seconds of tracing. This short run checked the output
  path and memory. It does not estimate convergence. Re-developing the
  first three from linear float images at the original exposure and
  grade reproduced all three PNG files exactly.
- A shell collecting launcher output could keep the parent pipes open
  for the entire photo. The new `--background` process owns its streams.
  After the launching process exited, paused a lake photo at 38/192
  samples, resumed at 38 and reached 192. The following 16-sample room
  completed too. Use the pause file and checkpoint before a reboot.

### Older Sodium replay and local media timing

- Replayed the furniture fixture on Sodium 0.6.13 for Minecraft 1.21.1,
  with the same test settings as the Fabric and 0.8.15 runs above.
  ModelCaptureTest passed. The visible count sequence was 128, 16, 0,
  128 and each count matched the skipped game draws. Render layers supplied by other mods need separate tests.
- Compared inline mist (A), out-of-line traversal (B), and one shared
  air and submerged traversal site (C) on the RTX 5060 Laptop.
  Balanced spectral, 5 bounces, 300 frames each, 960 × 540 tracing
  into 1440 × 810, DLSS Quality. GPU medians in ms in launch order.

  | View | A | B | C | C | B | A |
  | --- | ---: | ---: | ---: | ---: | ---: | ---: |
  | Spray | 49.344 | 48.671 | 48.315 | 48.462 | 48.371 | 49.375 |
  | Falls | 56.690 | 57.427 | 55.909 | 56.872 | 56.933 | 57.942 |
  | Timber | 24.599 | 24.843 | 24.883 | 25.342 | 24.826 | 25.374 |

  C improved both water medians in both pairs. Changes to p99 in spray
  were −2.6% and +10.0%, in falls −13.1% and +9.2%. Neither change
  offered a reliable benefit across all measurements. Kept A.

### Rejected reduction to three wavelengths in Fast

- Tried removing one transmitted lane after a complete camera split.
  For a matrix of four XYZ responses, the vector of signed 3 × 3
  minors lies in its null space. A random choice of the two nonnegative
  weight vectors at the endpoints can preserve a flat spectrum while
  retaining unit expected weight per lane. Rare endpoints needed a
  lower bound on selection probability and the corresponding weighting.
  The trial still traced all four wavelengths on overflow and used the
  original roulette probabilities.
- RTX 5060 Laptop, DLSS Quality, 960 × 540 to 1440 × 810, 210 frames,
  5 bounces, synchronous preload. GPU frame medians in ms, in launch
  order. Each run discarded the initial warmup.

  | Camera and mode | Four | Trial | Trial | Four |
  | --- | ---: | ---: | ---: | ---: |
  | Falls, Fast | 50.261 | 47.112 | 49.496 | 50.280 |
  | Jet, Fast | 44.171 | 43.230 | 43.898 | 44.839 |
  | Timber, Fast | 23.029 | 23.106 | 24.285 | 23.466 |
  | Falls, Balanced | 56.282 | 56.676 | 57.674 | 57.175 |

  The jet improved 2.1% in both pairs. One pair on the falls had a
  4.4% higher p90. Even the unchanged Balanced branch spent longer
  in both medians. This small and inconsistent gain did not justify
  noise from discarding wavelengths, or a separate program to avoid
  the dynamic branch. Kept all four paths.

### Solar image beyond the camera's height map

- Isolated key radiance by path class at full-resolution sensor
  coordinates. In a harbour at low sun several air collisions saw the
  reflected disk beyond a survey boundary. Looking at five alternate
  in-bounds columns still missed many of the peaks.
- Independent PT now tries the candidate elevation for mist outside
  the survey. The on-map dry test and the ordinary phase sampler
  remain. In the neighbouring harbour patch, four independent seeds
  gave 37 then zero large values against a low median. In the central
  patch, 49 became 22. No improvement farther down the water.
  [Setup and metrics](transport-validation.md#mist-beyond-the-surveyed-water).
  Version 8 is the new offline water proposal. The live default remains
  2 and merging retains its own partition. Updated the checkpoint tag.

### Selecting a sampler for still images

- Used raw full-resolution crops, with 320 complete camera samples
  per pixel, one seed from each saved take and a second seed 9831.
  Compared independent PT, two light samples per vertex and branched
  PT. All used the same sensor coordinates per view. These measurements
  precede the extra primary reflection samples.
- The score is half the squared difference of the two linear EXRs,
  averaged across pixels and channels after dividing by the squared
  reference channel plus a squared floor. The common reference is the
  mean of all six images. The floor is 2% of mean reference luminance.
  Multiply by mean tracing time, then divide by the result for PT.
  The last two columns are estimates, lower is better.

  | Region | Sensor rectangle | Two lights | Branched |
  | --- | --- | ---: | ---: |
  | Lamp behind a drop | 2550,1178,312,208 | 1.47 | 1.34 |
  | Wet pane | 2170,1480,264,152 | 1.58 | 1.09 |
  | Pier planks | 1590,1440,316,192 | .99 | 1.51 |
  | Pier posts | 2480,625,256,176 | .93 | 1.58 |
  | Flowers | 2640,180,280,208 | 1.45 | 1.06 |
  | Lantern edge | 1490,945,290,196 | 1.26 | 1.07 |
  | Harbour reflection | 2050,1610,308,164 | 1.31 | 1.02 |
  | Lighthouse wall | 1460,1035,300,168 | 1.63 | 1.37 |

  Retained a single light sample as the general setting. The pier
  is a candidate for `--light-samples 2`. A few crops and two seeds
  cannot establish a general result for dark interiors.

### Directing a night shot

- A `channels` line on a weather track selects the groups after the
  two clocks and the horizontal velocity. A director can now fade a
  celestial light without supplying replacement values for the whole
  recorded atmosphere. All positional layouts still work. A 23-value
  row includes stars and built-in aurora. `WeatherTrackTest` covers
  reordered groups, seeks, range errors, unkeyed local layers, and the
  new `--night` and `--stellar-sky` controls. A [night example](../examples/weather/polar-night.txt)
  animates a plateau in simulation time.

### Direct water images and scripted airglow

- Guide 9 separates a single smooth primary reflection of a small
  sun or moon in the independent GPU camera. The eye segment and
  reflected segment must both clear the same visibility tests as the
  normal walk. Use a shared path flag for this precise partition and
  clear it at the next hit. [Water](water.md#a-direct-reflection-in-the-camera)
  describes the budget. [Transport validation](transport-validation.md#water-as-a-camera-mirror)
  reports four seeds at the sensor, the plane reflectance, plume
  extinction and a control with a window only on the return leg.
- `FilmWalkTest`, independent PT with dispersion, 24 passes at 1152 × 648,
  mean wall ms per pass after the setup pass on the RTX 5060 Laptop.
  Each column is one sweep with the same binary. Numbers in order.

  | Scene | 8 | 9 | 9 | 8 |
  | --- | ---: | ---: | ---: | ---: |
  | Low sun at the tower | 82.38 | 81.49 | 80.46 | 80.40 |
  | Wet pier | 120.15 | 118.84 | 113.96 | 115.83 |
  | Cabin | 119.82 | 119.39 | 118.70 | 118.46 |
  | Flowers | 113.54 | 111.46 | 114.75 | 111.98 |
  | Lake | 88.23 | 85.03 | 86.00 | 86.26 |
  | Timber | 81.37 | 79.67 | 81.00 | 80.52 |

  All SHA-256 sums agree except the radiance and second moment
  planes at the tower and lake. Across the six cameras the measured
  change was −0.69%. A prototype with a constant eight samples
  compared to the earlier binary gave +0.89%. There is no clear
  full-frame speed win. The two regions on the reflection itself
  cost 9.8% and 6.5% more. The central RMS of per-pixel luminance
  standard deviations fell by a factor of 12.9.
- Added [polar arc](../examples/packs/polar-arc.sgi), a programmable
  spectral curtain with a wavelength proposal and post grade.
  Tested the arc against a catalogue star field above a lake at
  832 × 468, 96 spp. A track controls the sky, wind and weather
  while retaining the other recorded values.

### Inspecting a running still

- Moved the camera preview to `FilmPreview`. The old integer box
  dropped the top or right edge of images with incomplete boxes.
  Compute exact overlap and account for the sample count of each
  input pixel before display. `FilmImageTest` puts all red and blue
  energy in the last column and row of a 961 × 543 sensor with
  variable weights, checks the 478 × 270 integral and compares
  every top-down ABGR pixel with the published PNG.
- The gallery requests one replaceable camera preview during long
  PNG and full jobs. The file uses a progress readback, including
  the camera's display transform, before denoising and precipitation.
  None of the progress files are required for publication or resume.
  Three tests address the gallery, EXR-only jobs and headless defaults.
- Tested a separate background queue of 3840 × 2160 PNG proofs
  with OIDN and the perceptual display. The star field with four
  programmable stages ran 40 spp in 52.0 s, the sunny bay 36 spp in
  36.0 s and the wet pier with two light draws per vertex 24 spp
  in 52.3 s. Tracing times exclude the final output. Progress images
  appeared at 24, 31 and 14 spp respectively. All three reports
  passed the runner's size and sample checks. The highest observed
  total GPU memory use in a six-second poll was 4741 MiB. Short
  peaks may fall between polls. The earlier full-output memory
  test still sets the working allowance.

### Error estimates and idle pixels

- With 4096 pixels at constant radiance, dropping a single pixel from
  the second moment passed every automatic stopping test. So did
  overflowing that moment. The old relative MSE was zero because
  only measurable pixels entered its denominator, and neither
  percentile saw a single missing observation.
- Moved measurement to [FilmStatistics](../src/main/java/dev/spectralgi/FilmStatistics.java).
  An error-based stop now requires a measurable full image. A
  time or sample cap remains independent. An error-only job with
  a corrupt accumulator reports the failure instead of running
  indefinitely. An idle pixel can receive new samples. A zero
  luminance scale leaves the relative error undefined.
- Added coverage to the receipt and tests for unequal film weights
  and moment counts, invalid sums, a single unfinished pixel, black
  films and every threshold mode. For 120 random finite films with
  independent counts, the original and current four-number results
  gave identical SHA-256 digests.

### Separating sky models at zero starlight

- The catalogue used the sign of starlight as part of the sky cache
  key. The signs of zero compare equal. The calibrated airglow and
  cloud floor remain different from the original field even at zero
  star and moon gain. Keep both night features in their own key and
  reset live reconstruction on discrete model or lunar phase changes.
  Small gain changes still use temporal reconstruction.
- In [StellarTest](../tests/StellarTest.java), cold linear green in a
  narrow field towards Arcturus was 0.000134188 with the new background
  and 0.001104126 with the legacy one. Switching modes in the original
  renderer interchanged those readings. After the fix the two
  readings match the respective cold bakes to nine decimal places.
  The exposure, lunar flux and DLSS dome tests also passed.

### Wavelength proposals in a mixed night scene

- Measured [polar arc](../examples/packs/polar-arc.sgi) with a catalogue,
  water dispersion, trees and a low moon at 3840 × 2160. Only the
  wavelength proposal changed. For each pixel take half the squared
  RGB difference of two independent seeds, combine channels with
  luminance weights and divide by Y² + (0.02 × mean Y)². For a
  common scale Y is the luminance averaged over every render of the
  same strip. The scale depends on the measured samples. This is a
  paired variance diagnostic, not a reference error or a bias bound.
- First strip at (1420, 120), 208 × 1944, 160 spp, seeds 4237 and
  13743 in reverse proposal order. Mean GPU ms include tracing
  only. Independent PT, RTX 5060 Laptop. Region boundaries are at
  rows 850 and 1380 within the strip.

  | Constant added to peaks | Sky | Woods | Reflection | All | ms |
  | --- | ---: | ---: | ---: | ---: | ---: |
  | 0 | .00629 | .14853 | .47959 | .18239 | 14556 |
  | .020 | .00250 | .08393 | .27915 | .10497 | 14474 |
  | .055 | .00247 | .06494 | .21829 | .08212 | 14416 |
  | .160 | .00406 | .06009 | .19386 | .07440 | 14441 |
  | .420 | .00620 | .06353 | .19298 | .07602 | 14574 |
  | No proposal stage | .00722 | .16332 | .52706 | .20059 | 14648 |

- Kept .16 for the mix of sources. Checked at (2848, 64), 208 × 2008,
  256 spp, new seeds 68663 and 14159. Variance fell from .07909 to
  .03059, mean GPU time changed from 20446 to 20741 ms. The camera's
  own second moments using the same common scale gave .08337 and
  .03473. The two mean luminances differed by 0.006%. A close-up
  of the curtain alone may favour another distribution.

### Live branch and light trials

- Screened four changes with `RtTime`, Balanced, five bounces,
  transmission programs ready, 960 × 540 tracing, DLSS Quality at
  1440 × 810. Median GPU ms for the final 120 of 180 calls.
  The two baselines bracket the tests. Compilation of a separate
  Java build overlapped the fourth row. These single sweeps are
  for rejection, not reliable comparisons of small speed changes.

  | Trial | Spillway | Daytime jet | Timber |
  | --- | ---: | ---: | ---: |
  | Baseline | 57.725 | 49.145 | 25.454 |
  | Recreate packet from ticket and reuse a spare origin | 57.772 | 49.754 | 25.950 |
  | Short visibility probe before treating films | 57.410 | 50.164 | 25.350 |
  | Evaluate spectral light before visibility | 61.748 | 52.013 | 28.274 |
  | Both lighting changes | 60.248 | 50.536 | 27.238 |
  | Baseline | 57.264 | 49.343 | 25.625 |

- The packet trial reduced live trace state from 1056 to 1024 bytes.
  The reduction did not translate into a repeatable improvement on
  these scenes. None of the four variants ships.

### Recoverable stills and error coverage

- Detail crops now report moment coverage and omit relative errors
  when unavailable. At one sample, the 43 × 28 crop reported
  `error_pixels=0/1204`. The 9- and 23-sample crops matched the
  corresponding full-frame pixels bit for bit in both GPU path
  modes. A 9 + 14 continuation also matched uninterrupted output.
- A retained checkpoint now has its own byte count. The stills
  runner rejects a truncated file and retries a briefly busy state-file
  rename without exposing incomplete JSON. A persistent failure
  leaves the last complete state in place. Tested both reader cases,
  truncated checkpoints and legacy reports.

### A live warmup without a capture

- [Headless warmup](testing.md#warming-the-live-programs) loads a sky
  and exercises the requested live transport. The poll also covers
  the optional transmission link when dispersion is on. Consume the
  finished results by tracing the 32 × 32 probe. Read back its raw
  channels and require finite output. A malformed option or pack
  fails before GPU setup. The long spectral preview poll shares the
  elapsed-time notice.
- Default spectral with dispersion, two independent JVMs, a fresh
  private `OPTIX_CACHE_PATH`, RTX 5060 Laptop, driver 621.47. Whole
  process time was 63.075 s then 2.036 s. The launch and readback
  inside the command took 62.796 s then 1.819 s including native
  setup. Another mask may need separate compilation. The live
  timing regression exercised RGB warmup without dispersion and
  a subsequent camera recording on the same JVM.

### Reference lifetime, exposure and the live resolution budget

- Move ownership of the frozen environment to one weakly held world and
  tick sequence in `ReferenceEnvironment`. Changing worlds or rewinding the
  simulation releases sky, atmosphere, local events and program together.
  Invalidate the camera colour sample and floating origin on that frame.
  Discard a published view when the world or atlas goes away. Rebase the
  saved events from their original origin on every move. Keep the current
  pose, immersion and coverage. Re-evaluate an extension that changed the
  exposure when a display edit could alter its result.
- Reference history stores scene-linear radiance. Compensation and gain can
  change the compensated roulette probabilities but their display values
  do not invalidate a sample. A lighting or weather edit still refreshes
  the sky. `LiveCompileTest` reproduced a count of 1 instead of 2 on the
  old host. The corrected host reports reference count independent of
  metering. The test checks it against every pixel in linear RGBA on RGB
  and spectral frames, through exposure edits and pack switches.
- Skip stale GPU timings during raster fallback. Freeze reference resolution
  at the configured ray limit. In the first live check, the controller
  stepped from 960 × 540 to 1024 × 576 on frame 37 of the static RGB take.
  That turned 101 accumulated samples into 1, even with a stationary
  camera. Reference now bypasses that controller and the DLSS preset.
- The [director check](testing.md#reference-accumulation-in-a-running-client)
  uses shot-scoped reference overrides and exports `reference_spp`.
  On the RTX 5060 Laptop with Sodium 0.8.15, the fixed 1280 × 720 test
  retained 1024 × 576. The spectral take went from 101 to 196 and RGB
  from 373 to 468 including preroll. Both reset exactly on frame 96
  (ambient light) and ended at 43. All 49 subsequent frames were live
  DLSS RR at 853 × 480 internally. Initial counts depend on scene loading.
  The old test output fails the new checker. The Java suite now covers
  reference ownership, the frame budget and interactive resolution.

### Suspended decks in the horizon mesh

- A live upward view across a test lake showed two large rectangular
  patches obscuring the polar arc. The same saved camera with custom sky
  on and off had no wall. Enabling `captureHorizon` put five blocked
  sightlines on Z=752, under a one-block snow and ice platform at Y=208.
  The old height field represented every non-leaf column as solid.
- The one-block mesh now probes at most 16 cells of connected roof and
  looks for two consecutive air cells. A separated upper surface reuses
  the canopy mesh, with a visible underside and ground or water below.
  Empty sections can be skipped during the search for the lower layer.
  Free fluid surfaces keep their original water approximation. The
  single-height distant mesh prefers known land or water when clearance
  reaches one full section. The optional region reader requires positive
  evidence of air and leaves missing palette data alone.
- This remains a two-surface approximation. It cannot encode stacked
  bridges, deep caverns or the underside of every thick overhang. A high
  structure can disappear at the single-surface transition. These rules
  do not alter exact block meshes or previously recorded scenes.
- With the same camera, platform and Sodium 0.8.15, the horizon faces on
  the platform edge intersecting Y=90..188 fell from 12,448 square blocks
  to zero in the radius-8 snapshot and from 9,312 to zero at radius 12.
  The true edge areas stayed at 128 and 96 respectively. The formerly
  missing last row of underside had those same areas after the fix.
  The region test decoded 1,689 chunks from a separate QA save. Tests
  cover contact, negative heights, the vertical clip, known lower water,
  a short gap, missing sections and four coarse levels.

### Checking the two-lamp GI fixture

- The light quads in `GiCheck` faced the wall at X=8 from X=7.9.
  The short floor block also had inward sides. Four trials isolating
  those windings retained the original accumulation and crop rules.
  Each trial used a fresh reference for its geometry. With
  4,000 reference frames and 600 test frames including 32 warmup frames,
  the pooled DI+GI green error across 16 tiles was 8.6415% originally,
  0.3086% with lamps turned, 8.6415% with only block sides turned and
  0.2789% with both fixed. The statistic divides the sum of absolute
  tile errors by the sum of reference greens. A longer 12,000 / 4,032
  pair gave 1.9516% and 0.11324%. These are changes to the test scene.
  They do not establish an estimator improvement.
- The released test validates inputs, signed lamp orientation, finite
  reference energy and coverage. Shared integer edges now include all
  36,000 pixels of the 240 by 150 crop. Double accumulators and reuse of
  the read buffer replace the old per-frame allocation. In the revised
  lamp scene the green ratios to the reference were 1.0014 for DI and
  1.0002 for DI+GI. The opening, open ground and leaf controls also ran.
  The two-degree pan reports wall time only. A static reference would
  follow the wrong camera.

### CPU film inspection outside Minecraft

- [Film Desk](../tools/film/desk/README.md) consumes the public film,
  camera and graphics interfaces. An existing composite already contains
  weather. It is developed once. An explicit post program is replaceable
  without changing the traced result. The viewer compares the full PNG
  with the saved reference, reports signed linear samples, and can mark
  endpoint codes without baking the overlay into the result.
- The CPU worker coalesces grade changes. Bad reads preserve the last
  proof. Saving requires an idle worker and a fresh PNG name. A text
  chunk records the display recipe without local paths. A legacy queue's
  adjacent program is accepted only on exact reference reproduction.
- Two independent builds of the standalone 31-class viewer matched.
  Both languages passed the offscreen Swing test, including a 980 by 668
  layout. Four 3840 by 2160 pilot takes reproduced 33,177,600 RGB pixels
  exactly, including two weather composites. The wet walkway also passed
  the UI, layer, program replacement, export and overwrite tests at that
  resolution. These checks exercise display reproducibility, independent
  of the convergence of the source render.

### Separating reference history from world updates

- On a stationary coast set, an uncontrolled rehearsal had three extra
  reference restarts in six takes. Sodium 0.8.15 restarted on frame 14
  (spectral) and 50 (RGB), the base client on frame 122 (RGB). There
  were no extra restarts on 0.6.13. The three affected takes also each
  logged a secondary terrain submission during recording. Submissions
  can be filtered as identical, and one-second timestamps cannot establish
  which block changed.
- The [cabinet reference check](testing.md#reference-accumulation-in-a-running-client)
  freezes world ticks after setup and releases them before the live
  take. No change to the renderer or to the sample acceptance rule.
  On the same three client configurations, 834 recorded reference frames
  at 1024 by 576 retained history through the gain and EV changes,
  restarting only at the ambient change on frame 96 of each take. The
  147 subsequent live frames returned to DLSS RR at 853 by 480.
- Repeated with deliberate server edits on 0.8.15. A no-op on frame
  12 preserved history. Placing a sea lantern on 36 and removing it on
  60 restarted the buffer on 38 and 62 on each take. The RGB test edits
  a cell behind the camera. Both also restarted on 96. Use `--edits` on
  both the preparation and validation commands to reproduce the test.
  Require one restart before the next metering operation for each real
  edit, without fixing the server-to-upload delay at two frames.
  Eight CPU tests exercise the director and reject false passes.

### Checking the packaged bridge

- Replaced the old standalone driver experiment with a MinGW caller of
  `ngxb_query`. The experiment used an account-specific directory and
  invoked unknown virtual methods. The new [bridge check](testing.md)
  extracts exactly one bridge from a trusted jar and uses the shared
  C entry table. It restricts dependency lookup to the system directory.
  No SDK parameter objects cross the compiler boundary.
- The packaged revision 2 returned seven functions in 56 bytes. Nine
  invalid queries failed without changing the empty or populated table.
  Fault injection caught a missing export, old revision, lax size check,
  missing evaluator, table reset on failure and null output acceptance.
  A valid sentinel table passed without calling its functions. Jars with
  zero or two copies of the bridge failed before loading a library.
  Real reconstruction and session ownership remain separate GPU tests.

### 2026-12-20 — Direct spectral comparisons on the desktop

- Added a [material lab](../tools/materials/lab/README.md) for trying a pack with
  the stock compiler, archive checks, lamp source and projected spectral BSDF.
  It loads a CPU library built separately from the mod. The two images use the
  same fixture and exposure. Picked points always have 471 wavelengths, inclusive
  of 360 and 830 nm. No game, graphics driver, or startup of a renderer session.
- In the [optical tests](../tools/materials/lab/OpticsTest.java) the normalized
  normal-incidence peaks on eight metals with zero, 117 and 509 nm films agreed
  with an independent amplitude calculation within 1.44e-6 absolute across
  2,280 points. The direction swap measured a maximum difference over sum of
  5.95e-6 or less at 15,072 nodes. Reintegrating 720 channels from the returned
  lamp and scattering data matched the signed image within 3.19e-8 scaled absolute
  error. Tested 15 initial stage edits and ten malformed requests.
- A 571 nm synthetic feature with width parameter 0.5 nm fell between preview
  bands. Promote both sides of a comparison to 1 nm for any eligible intrinsic
  reflectance, thin film, conductor or spectral attenuation edit. The grid still
  cannot bound error for arbitrary sub-nanometre variation.
- For other materials choose knots by the fifth root of the combined lamp
  spectrum times absolute RGB detector sensitivity, including a sampling floor.
  Accumulate the full 1 nm lamp and observer against a local interpolation basis.
  Fixed grouping at interval centres on 218 small material fixtures gave pooled
  RMS errors relative to signal RMS of 0.251% and 0.0233% at 24 and 64 knots.
  The new rule gave 0.0101% and 0.00155% on the same fixtures. A variant that
  emphasized the visible middle failed a 375 nm source on a petunia sample.
  Across 96 line-lamp checks (12 centres, eight samples) the worst single
  24-knot relative RMS was 0.0175% or less. These comparisons test preview
  integration against the same geometry at 471 nodes. They do not bound the
  error of a transport estimator or the quality of an in-game material.
- The [offscreen UI test](../tools/materials/lab/LabTest.java) checks English
  and Chinese layouts, a draggable comparison, invalid edits and recovery,
  rapid setup changes and exact replay of six exported files. The saved lamp
  CSV can be reused as an input spectrum. Program and fixture settings remain
  separate, and the lab never writes a game configuration.
- The editor initially reopened only program text. Loading a saved comparison
  now restores the complete recipe at startup, on open, on drop and on reload.
  Tests perturb the light, surface and exposure before reloading and reject a
  stale program, a mixed selection and a comparison appended as a program.
  The last valid measurement remains available on these failures.
- The manual water slider exposed a combination that the game wetting model
  deliberately skips. On brushed metal the substrate was attenuated but the
  outer reflection was missing. At 550 nm, normal incidence on fully coated
  brushed copper (0.47 perceptual roughness) changed from 1.00129 to 8.97122
  per steradian after restoring the isotropic water lobe for the fixed lights.
  This is a directional peak. It is not integrated reflectance. The shipped
  renderer's natural-rain metal exclusion is unchanged.
- The wet-surface index stage already changed the response. Report it as active
  only when there is water and switch spectral index edits to the 471-node
  evaluation. The independent interface check spans three metals, two coverage
  values, four angles and four combinations of brush and index controls.
  Maximum absolute difference divided by max(1, expected) was 6.88e-7 over
  45,216 values. The stage suite now exercises 16 individual edits.

## 2026-12-26 — Light transport and camera stability

These are development comparisons on a GeForce RTX 5060 Laptop GPU. The
camera, integrator and measurement domain matter. In particular a change
in the variance of the raw sample is not a prediction of a change in the
variance of the displayed image. Some of the experiments below use severe
fixtures to separate two possible sources of an error.

### A measured camera edge for every wavelength

The camera edge has an additive term and a transmission. For a successful
water reconnection the tracer saved the incident hero throughput, entered
the interface with a neutral packet and rebuilt the throughput at the next
vertex. It rebuilt free flight, Fresnel and the refraction Jacobian. The
deterministic camera transmission was lost. Failed closures, ordinary paths
and reverse connections retained it. This gave different answers depending
on the very estimator meant to change the variance.

After deferred visibility checks, multiply each surviving lane by its own
transmission along the solved direction and distance. The original sample
already recorded the foreground radiance. Repeating that radiance here
would add it twice. The multiplier is independent of the free-flight
density, so the MIS denominator stays unchanged. The gas-only evaluation
uses the same height samples and coefficients as the full measurement.

[ReconForegroundTest](../tests/ReconForegroundTest.java) looks across
400 blocks at a submerged source. Switching the source off and subtracting
the second film removes the additive plate and sky. The entries are
fractions of the unobstructed signal, with 12 passes of an 80 × 48 crop.

| Camera edge | Earlier reconnect | Corrected | Control |
| --- | ---: | ---: | ---: |
| Partial landscape fade | 0.999854 | 0.507555 | 0.507556 |
| Beyond the edge | 0.999694 | 0 | 0 |
| Cloud between camera and water | 0.999709 | 0.047309 | 0.047309 |

The control disables wavelength reconnection. The analytic centre fade is
0.5075755 and an independent source at the water entrance measures the
cloud transmission as 0.0473086. [The CPU test](../tests/native/recon_front.cpp)
exercises 384 combinations of surface and volume endpoints, heroes, sky
quality and foreground. Maximum absolute transmission error was 5.96e−8.

The same reconstruction exposed a second problem at a grazing normal
map. Each wavelength sees a different outgoing direction. One lane may
fall back to the geometric normal while another still sees the shading
normal. A proposal using just the hero can have zero density over a
positive part of another lane's BSDF. Use an equal mixture of rebuilt
directions for both continuation and the competing direct-light weight.
A pair of otherwise unused component-sample bits chooses the lane, keeping
the random stream length. A medium still uses the full-support phase
proposal. In [the grazing fixture](../tests/native/recon_frame.cpp) the
number of uncovered directions fell from 2,716 to zero out of 46,080. The
missing directional integral was 2.52% on this constructed floor. The
largest absolute difference between observed event frequency and
quadrature over 1.2 million draws was 0.000954.

### Looking through a pane at water

The live RGB camera recognises a parallel slab returning the ray to air.
A following smooth, exposed water boundary can then split deterministically
like the directly visible surface. The extra closest-hit result stays
available to the walk. A wall or an ineligible boundary keeps the ordinary
path. The Fresnel factors, index change and transmission between the two
surfaces all matter. Preserve the glass as the first compositing depth,
and compress only the underwater part of the virtual ray for reconstruction.

[WindowPoolTest](../tests/WindowPoolTest.java) uses a luminous ceiling and
a shallow bright floor. In the clear case, before denoising, the pooled
per-pixel temporal standard deviation divided by mean luminance changed
from 2.327 to 0.0485. Mean luminance moved from 1.44220 to 1.44272
over 128 frames.

A separate on/off comparison of the water direction guide in a recorded
window crop reduced raw RGB variance by 99.37% over 256 frames at
448 × 252. After Ray Reconstruction at 1280 × 720, variance fell by 5.10%
over 96 frames and the median frame time went from 19.60 to 19.71 ms.
The first guide had a difficult second pane view where raw variance
*increased* by 29.83% despite a 61.66% fall at the 95th percentile.
Path records traced most of the remaining peak energy to repeated
underwater scattering. Extending the proposal to those events reduced
the pane's raw variance by a further 72.87% in a 384-frame comparison.
These are different experiments. The changes cannot be added together.

In moving water, a broad swell can be resolved even when the first
surface spans many centimetres. Motion matching now checks local angular
curvature in addition to the footprint, and rejects diverging or occluded
matches. At frozen time, camera translation can still change optical
parallax. For the moving-camera and moving-wave replay, the window
display error against independently settled views fell from 3.761 to
3.617 RMS code values. Across six runs the noise component rose from
1.590 to 1.617. Total RMS changed by less than 0.1% for the lake, ramp
and sea views. These are 960 × 540 output frames with 640 × 360 inputs.

### Ending a walk beside an area light

At the live scattering cap a medium collision can be arbitrarily close
to an emitting surface. Sampling that surface alone introduces an
inverse-square tail. When the cell contains lamps, keep one phase draw
and combine it with the lamp proposal in solid angle. Stop after
collecting emission along that segment. This also recovers directions
that reach lights through specular interfaces.

| Dense haze, pane, six scatters | Lamp only at cap | With terminal phase sampling |
| --- | ---: | ---: |
| Mean raw luminance | 1.89086 | 1.89115 |
| Temporal coefficient of variation | 6.406 | 1.903 |
| Largest sample | 23,713 | 153 |
| Median GPU time, ms | 1.068 | 1.110 |

The run used 880 frames of 112 × 64 samples at haze 0.095. Shortening
the budget to one scatter raised the mean by 15%, which required a
separate check. At 500 frames the new mean was 1.39261 and a phase-only
walk measured 1.39040. With additional height fog the two means were
1.35916 and 1.35848. No sample clipping enters these measurements.


### Lamp proposals and ray-query geometry

An area light has two ways to report its colour. A connection samples a
point on the lamp. A continuation can hit the same point directly.
The difference becomes visible on emissive meshes with vertex colour
gradients. The old connection used only vertex zero. A single black
corner could give an otherwise bright quad zero proposal weight.

* The light table keeps per-channel maxima as a conservative proxy on
  graded faces. A tag in the existing identity vector tells the emitter
  evaluator to interpolate colour from the original triangle. The medium
  in the four alpha bytes stays intact. Flat tints keep their compact path.
* Light selection carries triangle coordinates through candidate ranking.
  Only the winner needs to read the interpolated tint. A constant atlas
  coordinate, a colour gradient and a non-rectangular quad can coexist.
  Explicit uniform lights still use the first vertex colour throughout.
* A ray query reports the sum of the areas of both triangles for a lamp.
  The previous value was the area of the corner parallelogram and could
  be zero after the uniform-emitter fast path. A restricted texel
  proposal has its own area and a matching reverse density.

A JVM probe under a single lamp asked for 2,048 direct samples in each
case. At wavelengths from 450 through 610 nm it traced the direction
back from the diffuse receiver and compared the two spectral radiances
before filtering. The gradient used one shared texel. The table reports
mean values over emitter samples. Relative absolute error is the sum
of absolute differences divided by the sum of hit radiances.

| Face | Emitter draws before / after | Hit | Direct before | Direct after | Relative absolute error after |
|---|---:|---:|---:|---:|---:|
| Flat white | 1,013 / 1,013 | 50.00000 | 50.00000 | 50.00000 | < 1e-7 |
| White first corner | 1,013 / 1,013 | 24.36956 | 50.00000 | 24.36957 | 7.65e-6 |
| Black first corner | 0 / 1,013 | 7.93645 | no samples | 7.93644 | 1.46e-5 |

The reverse ray uses hit coordinates quantized to 16 bits. The regression
in [RayQueryTest](../tests/RayQueryTest.java) checks both gradients,
the area of a skew lamp from each triangle and the uniform fast path.


### A tilted dielectric over a scattering chart

A normal map changes the reflected term at the same point. Previously
the nonlocal lobe could still consume all the transmission of the flat
surface. In water the mapped interface can even be in total internal
reflection while the flat interface is nearly transparent. Bound the
spatial lobe at **both ends** by the energy available after the mapped
reflection. Retain the symmetric normalization for unlike finishes and
the chart's geometric projected measure. This can lose some energy for
steep relief. It preserves the directional support of the sampler.

The GPU [boundary budget test](../tests/BoundaryBudgetTest.java) sends
65,536 white-furnace queries per row through a rough dielectric with
subsurface transport enabled. Below are means of the actual returned
path weights, with estimated standard errors after the change. The
masked case must not cross a chart boundary. The other setups have to
exercise both local reflection and spatial scattering.

| Configuration | Prior mean | Mean | Standard error |
|---|---:|---:|---:|
| Air | 1.09246 | 0.93570 | 0.00151 |
| Water | 1.89459 | 1.01044 | 0.00679 |
| Grazing | 0.87381 | 0.81484 | 0.00282 |
| Finish change | 1.89522 | 1.01047 | 0.00679 |
| Masked chart | 1.89459 | 1.01044 | 0.00679 |

A separate CPU screen integrated the response at 2,048 points in each
of 11,040 air and 10,350 submerged configurations. The counts above
1.009 fell from 2,803 and 212 to zero. A flat air control gave 0.92335
before and after. The maximum relative discrepancy on 450,000 paired
reciprocal evaluations was 1.59e-7. These are finite tests. Very close
to a polyhedron corner, a reverse chart walk can still select a different
face due to floating point precision. Five such ambiguous walks were
seen in four batches of 534,403 displacements each, all within 5.35e-9
blocks of a corner.

Scalar CPU queries interpolate just the transmission in the same order
as the complete interface table lookup. After
checking table points and two million random inputs for bitwise equality,
the median lookup time for the tilted chart was 0.76 times the original
in a single-thread microbenchmark. This measures lookup cost alone.


### Foreground extinction on a reconnected camera path

A reconnected wavelength projects onto a new sensor position. Transport
between the eye and the water belongs to that position, including the
atmosphere and finite cloud segment. The primary camera path has already
deposited the in-scattered foreground. Add that source once. Multiply
the shifted subsurface result by the foreground transmission at its
destination. The correction does not add camera light in a second lane.

The [foreground regression](../tests/ReconForegroundTest.java) normalizes
to a clear view. With the foreground opaque the residual relative signal
dropped from 0.99969 to zero. With partial transmission it went from
0.99985 to 0.50755 (analytic 0.50758). In the cloud setup the corresponding
numbers were 0.99971, 0.0473087 and 0.0473086. In a separate dispersion
comparison using 16 paired seeds at 144 passes, the mean luminance
difference from path tracing was −0.0174% with a standard error of
0.0503%. A paired mean test cannot establish support for rare paths.

A mapped normal can face the outgoing ray at one wavelength and require
a geometric fallback at another. Give every active frame a chance to
generate the continuation and use the same mixture for the denominator
and the direct-light competition. The grazing screen previously lost
2,716 of 46,080 tested directions. With the mixture, all have support.
The CPU probe also exercises 204,288 masked values. A disabled lane
contributes neither weight nor a draw.

### Source sampling in extension integrators

A 24-bit Sobol value is a discrete index divided by 2^24. Mapping it
directly through the wavelength alias table always evaluates an edge of
the selected subinterval. The new [sampler overload](../src/main/java/dev/spectralgi/api/WavelengthSampler.java)
takes a point and uses the interval centre in double precision. Its
continuous-input overload is unchanged. Prism Path revision 7 starts
a new accumulation when upgrading the sample sequence.

As a diagnostic, integrate the fractional part of wavelength over each
1 nm bin. It should average 0.5. Evaluating all 4,194,304 indices at
four rotations gave a largest absolute discrepancy in the stock table
of 0.013889 before and 5.23e-8 after. For the narrow line example the
respective values were 0.015625 and 6.92e-8. A constant spectrum stayed
within 1.2e-7. These bounds apply to the diagnostic functions. Midpoint
quadrature can still miss structure inside a wavelength interval.

The ray query API now distinguishes a diffusion profile's spatial mask
from a cutout sheet's transmission proposal. Across 5,376 combinations
of material, reflectance and LabPBR blue code, 950 opaque records had
reported a nonzero proposal in the old Java view. None do now. The
256-byte native result layout is unchanged.


### A disc behind a ridge or a sheet

The detector estimate for a reflected solar disc could survive an
opaque terrain cutoff. The primary branch already walked the camera
segment. The replacement image must transmit through the same air,
cloud and landscape. A thin filter also divides the segment into
two distances, each with its own attenuation. The source on the
camera side of the filter stays outside its tint.

`PoolBoundaryTest` subtracts a black control at the same range from
each water exposure. The six GPU films use 48 × 40 pixels, 24 fixed
passes of strict path tracing, a fixed seed and no radiance clamp.
The partial-to-open response fell from 0.999700 to 0.505146 and the
closed-to-open response from 0.999401 to zero. Both builds measured
311,916 units of integrated absolute luminance in the open case.
`AerialTest` also checks a filter followed by open sky. Ray queries
return the foreground source in a spare sky result slot so a custom
integrator can add it once while retaining the directional light PDF.
The Java result remains 256 bytes.

### A torch that passes both depth tests

For a complete stock torch or soul torch, the terrain decoder retains
the handle and replaces the five bright faces with 17 quads. The first
two rings surround the original tip in its local frame. Upper rings
rise in world space. A purely vertical contour had exposed a corner
of the old mesh in the game's depth buffer. In two close-ups at
1600 × 900, 49 raster pixels remained inside the opaque traced area.
Both tests reached zero with the revised contour and depth testing on.
Changing the particle renderer had no effect and that trial was removed.

The colour break on each quad is the median of the two triangle areas
in texture space. We fit the existing integer emission scale after
measuring world area. In 864 combinations of atlas size, position,
orientation and emission, the largest relative discrepancy in integrated
emission for any one source texel was 0.0133% or less. This conserves
total output by colour. Its angular distribution changes. A frontal
dolly measured 15–19% more projected light than a flat tip. With
reconstruction, the coefficient of variation of tracked brightness was
0.81%, 0.84%, 0.88% and 0.89% at 60, 100, 150 and 188 blocks. These
values include the subpixel lamp filter. The flame shape alone did
not reduce variation.

Modified textures, nonstandard models and redstone torches keep the
input geometry. `-Dspectralgi.torchFlame=false` opts out on the next
launch. Already recorded scenes retain their geometry.

### A reconstructed flame in front of raster depth

At 100 blocks, two adjacent pixels in the game showed the raster
image even though the reconstructed torch was bright and opaque.
The jittered depth sometimes missed the tip. For opaque pixels in the
sparse light layer we now test an unjittered ray through the centre.
Only a first hit on the torch can bring depth closer. The pass leaves
colour and coverage alone. It does not fill translucent edges.

In a separate instrumented host build using the same GPU program we
sampled a 448 × 44 crop before and after this pass. Of 6,187
frames, 4,544 matched fixed poses. We observed
19,091 depth changes and no colour writes. Replaying the
saved raster depth for the 100-block view put both pixels in front
in 214 of 919
additional frames, in phases 2, 4, 6, 10, 12 and 18 of the jitter
cycle. This is a prediction with fixed raster depth. We did not
record the final composite on every frame. A foreground wall kept
the central source hidden in all 652 wall trials.

### Moving past nine torches

The first 188-block recording clipped the entire row of lamps even
though it was visible in game. We discarded that replay and recorded
all four distances again with a 14-chunk radius. All four scenes
contain 198 torch quads. The following headless replays isolate the
small-light filter, before the game composites the result.

| Internal | Blocks | Linear CV | Display CV | GPU ms |
| --- | ---: | ---: | ---: | ---: |
| 853 × 480 | 60 | 15.15% → 0.82% | 7.53% → 3.62% | 8.546 → 8.958 |
| 853 × 480 | 100 | 15.74% → 0.83% | 6.08% → 2.99% | 9.012 → 9.175 |
| 853 × 480 | 150 | 20.22% → 0.86% | 7.64% → 1.49% | 9.245 → 9.704 |
| 853 × 480 | 188 | 35.51% → 0.86% | 65.80% → 8.16% | 9.150 → 9.205 |
| 427 × 240 | 60 | 22.86% → 0.80% | 6.75% → 3.87% | 4.662 → 4.861 |
| 427 × 240 | 100 | 58.59% → 0.81% | 17.99% → 4.40% | 4.780 → 5.062 |
| 427 × 240 | 150 | 52.79% → 0.79% | 20.13% → 2.32% | 4.924 → 5.316 |
| 427 × 240 | 188 | 53.11% → 0.88% | 70.41% → 5.25% | 4.873 → 4.990 |

We ran off, on, on, off at 1280 × 720 with 36 warm-up and 96 measured
frames per run, moving 0.18 output pixels per frame. Each series
sums positive signal in a four-pixel radius above a local background.
We averaged each torch's coefficient of variation over the two runs
per setting and report the median across the row. Times average
the two frame-time medians. The filtered linear signal agrees with a
stationary 1600 × 900 in-game trace to within 0.558% after scaling
for pixel area. Both use the same lighting model, so the agreement
only tests consistency across resolutions.

### Moving a saved camera under water

Two camera tracks started under a pier in water, but their snapshot
had been taken in air. At 640 × 360 and 64 PATH samples per pixel,
the original medium left both views nearly black. With
`--camera-medium probe`, both matched the explicit water setting
`0x3f76e403` byte for byte in the display RGB and the unfiltered
beauty channel. This checks the starting medium for these views.
A path that crosses an interface still needs valid surface geometry.

### A bounded handoff between distant levels

A patch changing resolution must clip its walls against the surface
actually installed next door. A planned but queued level can differ
by many blocks. Each handoff now gathers the neighbours that own
affected walls. Nearby switches can share supports in the same batch.
A bounded search fits smaller jobs into the remaining upload slots.
A separate coverage key reacts to trace distance changes even with
the camera and loaded chunks held still.

A CPU replay used heights from 6,584 complete chunks, synthetic colours
and four interpolated camera routes. With a 64-chunk radius over 2,350
frames, the sum of missing wall area along shared coarse edges fell
from 24,837 to 1,819 square blocks × frames. This is a geometry metric.
It excludes missing chunks and does not measure visibility. Including
three stress routes gave 1,014,909 to 11,707 over 3,516 frames. Missing
columns stayed at 11,162 accumulated observations. Upload count at
the 95th percentile and at the maximum stayed at 10 and 16 per frame.
All 144 still captures retained their byte digest. On a synthetic
continuous landscape, the 28-step sprint at six frames per chunk took
137 frames to finish all refinement after stopping, up from 74. Some
surfaces can remain coarse longer while keeping the walls closed.


### Separating particle noise from the water interface

Profiling large live RGB samples on three submerged views pointed to
the solar connection *after* scattering, even on walks that started on
a rough bed. At that first surface the continuation now uses the ordinary
BSDF and a 10% mixture component aimed along the transmission lobe. Both
densities enter the throughput and the probability passed on to GI,
including the probability of surviving termination. A particle event
cannot become a diffuse GI anchor. [SunlitBedTest](../tests/SunlitBedTest.java)
compares a flat tank at several depths with and without the GI reservoir.
At eight blocks the measured mean was 1.29732 with GI and 1.29754 without.
The coefficient of variation of a single sample with GI fell from 6.75 to
0.803. The camera and the medium are stationary.

In a separate paired replay, each row uses two orders of the same
recorded views. The two variance columns use different resolutions and
measure different outputs. The first uses 416 × 234 unfiltered RGB
and the second 960 × 540 display pixels after ray reconstruction.
Times are the mean of the two median GPU frame times for the display
case on the laptop. These numbers isolate the bed proposal before the
later side-exit change.

| View | Raw temporal Y variance | Display Y variance | GPU ms before | GPU ms after |
|---|---:|---:|---:|---:|
| Dive | −97.84% | −0.87% | 12.83 | 13.29 |
| Submerged | −93.11% | −3.60% | 9.54 | 9.84 |
| Up through the cone | 0.00% | +0.50% | 10.46 | 10.24 |
| Waterline | −94.85% | −0.89% | 9.37 | 9.54 |
| New pier, below | −85.30% | −1.93% | 12.58 | 13.27 |
| New pier, channel | −88.49% | −1.02% | 11.82 | 11.85 |
| New pier, air | 0.00% | +0.08% | 14.39 | 14.35 |
| Window | 0.00% | −0.10% | 12.40 | 11.99 |

A second way of starting more water walks was slower. One version
reduced display variance by 7.2% and 9.9% in two views but increased
frame time by 22.5% and 30.5%. We left that approach out of the
default. Scheduling existing starts from opposite ends of the queue
improved the median of paired GPU frame-time ratios to 0.934 on
six views at 1600 × 900 and 0.960 on the separate set. The queue
order can affect floating-point summation and reconstruction history.

### Sunlight through a water wall

A ceiling beside a shallow pool revealed an assumption in the live
RGB direct-light query. All exits were treated as horizontal, and a
sheet of glass touching the water could also lose the whole term.
The proposal starts on the air-side disc and picks a possible boundary
axis. A continuation that reaches a different boundary retains BSDF or
phase sampling. The matching path needs the change of solid angle, the
transmission of each interface and the selection probability of the
axis. An ordinary flat pool with no side walls can skip that selection.
Keep the conditional law for the particle direction consistent with any
shared draw of the sun. The strict spectral integrators have their own
source samplers.

In a CPU check with the vertical component of the sun at 0.2, direct
luminance through the wall changed from 0.181 to 1.257 ± 0.008
(one standard error) against 1.249 from independent integration. With a
short roof that blocked the fictitious top exit, the old value was zero
and the new estimate stayed at 1.257. A separate single-particle check
integrated over the finite source for four water depths (0.18, 2, 8
and 14 blocks) and two sun heights (0.15 and 0.8). At 4,194,304 draws
per case all eight means were within 1.94 estimated standard errors.
This only checks those transport terms. Complex stacks, arbitrary
wedges, finite bounce limits and reuse need separate tests.



In a separate GPU test with one bounce, a 45° source should give the
same direct light through the top or side of a flat tank. For open
water, the old top, side and sheltered side means were 1.72468,
0.92692 and zero. The revised means were 1.72467, 1.72306 and 1.72216.
With touching glass the sheltered side read 1.66449 against 1.67092 at
the top. With ice it read 1.71346 against 1.71522. The permanent
[WaterExitTest](../tests/WaterExitTest.java) also rotates the apparatus
around the vertical and records the raw samples before reconstruction.

### A water path for the camera

Separating extinction from display is important here. I integrated a
single fixed water segment against the tabulated colour matching functions,
the solar spectrum and a simple daylight filter, relative to zero length.
At 1.9 blocks the red to green transmission ratio was 0.640. The three
live RGB wavelengths gave 0.681. In that case the RGB approximation
transmits *more* relative red. This calculation excludes the bed,
reflected sky, particles scattering light into the camera and the
display curve. A coloured shallow is not by itself evidence of an
extinction bug.

The optional [tidal camera](../examples/packs/tidal-camera.sgi)
uses a separate pinhole guide through up to four smooth interfaces.
The guide measures the first liquid segment and stops. At one and two
blocks on the shallow chart, the sampled display RGB values at noon
changed from (188, 236, 238) and (148, 227, 237) to (200, 235, 236)
and (169, 226, 234). At six blocks both read (90, 195, 218). Under
the surface the pack partially adapts white balance, with less correction
in the bright escape cone. The linear film remains available for a
different grade.

### Night on a finite landscape

At fixed exposure the adapted foot on a saved linear image lifted the
midnight median from 51.1 to 60.0 in eight-bit display units. The
1st and 99th percentiles on a thunderstorm image moved from 20.0
and 38.2 to 11.9 and 47.2. Reprocessing the noon and overcast images
gave identical codes. In two separate game runs at 1920 × 1080 with
moving clouds and automatic exposure, midnight medians rose from
49.8 and 46.2 to 58.8 and 56.1. Noon held at 142.8. The corollary
is less wide-scale contrast in parts of the moonlit sky. Storm and
cloud states vary between launches.

The raster terrain fit now removes that foot from the display sample
before fitting, then reintroduces its luminance without amplifying a
tint error from the light map. Sharing the basis across channels reduces
the fit readback from seven to three render targets (161,280 to 69,120
bytes per update). This is a bandwidth count, not a measured frame-rate
increase.

At a distance of 1,000 blocks a different failure appeared. Some live
stages still interpreted finite hits as sky although the ray interval
extended to 2,048. Use one depth sentinel for the meter, motion,
reconstruction and final depth test.
[RidgeMeterTest](../tests/RidgeMeterTest.java) moves a lit plane from
952 to 1,024 and 1,456 blocks, far enough from the outer fade of the
1,920-block test landscape. Four exposure offsets of +0.411, +0.486,
−0.688 and −0.709 EV fell to −0.0003, +0.0103, −0.0059 and −0.0061 EV.

The cloud reprojection still uses the opacity centroid where the camera
is inside the deck. A two-axis variant reduced the aggregate error in
one replay, but increased it by 4.97% on the cloud-interior portion of
the separate set. Keep one scalar inverse distance per texel. At the
tested resolution its storage fell from 9 MiB to 4.5 MiB. A CPU replay
of 672,000 rays, including the poles, longitude wrap and thin cloud,
returned the same indices, weights and directions with both layouts.
This equivalence does not mean that a reused cloud map is identical
to a fresh bake.

### Keeping the shore in the picture

A cabin above the water exposed a gap between the last fully traced
section and the server view distance. The renderer reserved the entire
square for detailed geometry. Inside the outer four chunks of a 16-chunk
view with a 12-chunk trace, this could leave only a raster silhouette.
There was no corresponding hit for the shadows or for a reflection.
The one-block surface now continues into the ring. A coarser mesh can
cover a pending upload outside the detailed square.

On a 1600 × 900 game capture with DLSS quality 2, compare the same
camera against a 16-chunk trace. Select stable foreground pixels in a
fixed window using raster depth and the longer trace. Across sunset,
noon and midnight the mean absolute difference in display luma over
7,647 samples fell from 49.78 to 7.99 on a 0–255 scale. Sunset alone
went from 82.02 to 10.59. Of 2,679 distant samples missed or poorly
covered in the original capture, the fraction with a positive traced
depth no farther than 1.03 times raster depth plus 0.3 rose from
19.0% to 97.8%. These figures use separate, settled frames. Raster
depth, camera depth and the final reconstruction can disagree along
a moving edge. The longer trace is a comparison image.

At the other extreme a fresh spawn at Y = 244 with a view distance
of eight chunks could never start the renderer. The Sodium adapter
waited for a nonempty mesh, but that camera could see only the distant
archive. Validate the mapped output hook and vertex format at startup.
Keep the existing fallback if the hook or layout is absent. Two fresh
loads with Sodium 0.8.15 then reached the game with 96-chunk stored
terrain. In the clear run the gorge view had 7,899 covered pixels
beyond 1,000 blocks and reached 1,544.7 blocks in view depth. With
a cloud base at 188 the top camera sat inside the layer. At a lower
camera the standard deviation of traced luma over 7,541 matching distant
pixels in the gorge changed from 4.90 to 4.69. Inside the cloud it fell
from 9.48 to 2.58 over 4,486 matching pixels in the upper view.

### Fresh samples for a trained movie frame

A warm automatic Adaptive exposure can inherit both a directional
guide and an estimator choice. Replaying the samples used to select
that estimator makes the next estimate depend on its own samples. In
a CPU experiment a unit stripe covered one quarter of each pixel in
a 16 × 16 tile. Using the native budget arithmetic with fixed synthetic
costs (bidirectional to path tracing ratio 5 to 1), 8,192 held-out
seeds and four iterations, replay gave 0.2478012. Fresh draws gave
0.2499360, a paired separation of 13.04 standard errors. At 20 iterations
the means were 0.2496514 and 0.2500371. A different stripe covering
three quarters of each pixel showed no significant difference in the
four-iteration test. This isolates selection bias under fixed costs.

[AdaptiveMovieTest](../tests/AdaptiveMovieTest.java) uses a stationary
emissive edge and six GPU frames at 49 × 33, twelve iterations each.
The last four frames used to repeat exactly. With a separate stream per
exposure, the edge means were 0.5182, 0.4889, 0.4924 and 0.5094. This
test catches repeated noise. It cannot establish unbiasedness of all
paths. [ShutterFilmTest](../tests/ShutterFilmTest.java) also exercises
the 24-bit wrap, history reset and CPU-only case. See the
[camera guide](camera.md#exposure-over-time) for resuming an older take.

### A valid mountain behind an unfinished corner

A jump of 178 blocks could leave a pillar floating in blue sky. Its
depth was still in the film. Two unfinished columns near the edge of
the exact square, outside the rounded game neighbourhood, could cut
the directional support field. The atmosphere then faded the whole
slope. [WorldHorizon](../src/main/java/dev/spectralgi/WorldHorizon.java)
lets an available reduced mesh cover these corners until a slab or a
fine mesh actually owns them. It gives partial corners priority in the
existing work budget. The atmosphere still respects genuine holes.
[TerrainEdgeTest](../tests/terrain/TerrainEdgeTest.java) covers the ownership
rule. The `horizonRing` switch controls the fallback.

Two isolated game launches repeated the same route at 1920 × 1080
with eight chunks of game and exact geometry and a 64-chunk horizon.
Each capture was requested about 0.8 seconds after the jump. Each
launch had a settled reference from the destination. We compared
matching screen coordinates, using only depth and coverage to
select them. The common reference mask has 341,548 pixels with
camera depth in (240,970] in the first reference, depth agreement
under two blocks and coverage above 0.98 in both references. In the
stable subset all nine pixels of the 3 × 3 neighbourhood also retain
coverage above 0.98 and stay within two blocks of their own reference
on both jumps being compared.

| Visit | Stable pixels | Full mask MAE before / after | Stable MAE before / after | Large blue increases before / after |
|---|---:|---:|---:|---:|
| First | 196,073 | 30.704 / 4.412 | 32.089 / 3.062 | 50,736 / 9 |
| Second | 197,508 | 48.844 / 6.257 | 49.633 / 3.457 | 74,880 / 41 |
| Third | 213,351 | 13.997 / 5.804 | 11.306 / 3.460 | 829 / 97 |

MAE uses display luma in 8-bit code values. The last column counts
stable pixels where both linear Y and blue exceeded the held frame
by 0.15 and 0.20 respectively. These correlated visits do not measure
streaming latency across machines. Geometry can still change from an
eight-block to a four-block grid over several frames. The second and
third visits showed transient steps at the pillar silhouettes.

### Backlit terrain at the depth test

A nearer game face can win the GL depth test after development has
already put lens glow in the traced image. Its replacement then looks
like a dark pinhole in a bright bank. The optional 192 × 108 RGBA16F
plane carries the same bloom sum into the replacement pass. The
pass applies it once where the traced image loses. The lighting fit
removes it before recovering incident light. An older buffer or an
older device module can omit the plane. The Java switch
`-Dspectralgi.farBloom=false` disables its use by the compositor.

A CPU sweep moved a point 16 units above threshold through 400
subpixel phases. Bilinear reduction delivered 0.594 to 8.727 times
the expected integrated energy at 1080p and 0.412 to 9.382 at 4K.
Area integration including fractional edge cells delivered
0.99918 to 0.99966 and 0.99859 to 0.99931 respectively.
[FarBloomTest](../tests/FarBloomTest.java) checks an odd-sized
GPU image with and without the volume plane, a short buffer,
disabled bloom and a sentinel after the advertised capacity.

The game comparison used a 1600 × 900 cabin window with 16 game
chunks, a 12-chunk trace and a 16-chunk reference. We selected
distant rejections by pre-change depth and reference coverage.
For 38 backlit pixels the mean absolute display luma difference fell
from 96.49 to 34.75. The count more than 80 codes too dark fell from
28 to zero. At noon the error on 45 rejections went from 56.41 to
37.82. At midnight it went from 17.56 to 11.82 on 48 rejections, but
the signed mean moved from +1.74 to +11.70. Surface simplification
and the night lighting fit remain visible sources of error.

### Distant surfaces in the adapted night view

The far lighting fit used to learn the dark adaptation of the trace
from whichever nearby surfaces happened to win the depth test.
Remove the extra luminance before the fit and reapply the camera
response at the receiving surface. The added luminance is neutral.
This avoids multiplying chroma errors in the game light map. The
fit now reads three targets per cell instead of seven.

A second coast, captured in four isolated launches at 1440 × 810,
used a 16-chunk game radius, a 12-chunk trace and a separate 16-chunk
comparison trace. The 616,060 selected samples cover six cameras.
The mask uses common opaque raster depth above 145 blocks, coverage
in the longer trace and a miss, low coverage or a late hit in the
shorter pre-change trace. The night subset uses 288,624 samples from
the same hillside at full moon, with a test lamp and at new moon.

| Camera set | Previous fit | With night response | With night response and terrain ring |
|---|---:|---:|---:|
| Midnight | 7.985 | 2.974 | 3.786 |
| Storm | 6.87 | 3.75 | 5.02 |
| Morning | 13.67 | 13.79 | 14.91 |
| Noon | 10.42 | 10.45 | 9.36 |
| All six | 9.281 | 6.488 | 7.012 |

The measure is mean absolute display luma difference, in code values.
On the midnight subset the terrain ring raised depth coverage from
97.2% to 99.6%, at a cost of 0.81 codes compared with the new fit
alone. The combined view still averaged 3.23 codes too dark. A
coarser surface can genuinely have a different normal or shadow.
The separate launches include exposure and weather variation.

### Scheduling reconnected paths

[The scheduler](../native/adaptive.cpp) can trace up to four samples
per pixel in separate launch rows. The absolute sample index still
determines the random stream. Exactly one thread owns each scratch
slot in a launch. A later launch on the same stream may reuse that
slot with an index larger by four, preserving even and odd groups.
[The fold](../native/recon_batch.h) combines those slots with the
existing sensor splats. This changes addition order. For a fixed guide,
tile assignment and number of samples the integrand, path proposals,
MIS denominators and image normalization are unchanged. The guide
learns from floating-point atomic updates and automatic scheduling uses
measured cost. Neither promises identical images between runs.

This path runs in strict Adaptive without merging on eligible
reconnected PT tiles. Photon caustics, PT key images, reconnection
pilots and hero control retain the serial path. For a comparison set
`SPECTRALGI_RECON_BATCH=0` before launch. It has no effect on the live
RGB renderer. [The host test](../tests/native/recon_batch.cpp) compared
350 dispatch layouts, 989,598 samples and 217,369 folds, including odd
sample counts, partial tiles and stale scratch. Launches fell from
1,722 to 505 for those layouts. No additional image buffer is required.

On one RTX 5060 Laptop GPU with strict forced PT, water dispersion,
no clamping and the same seeds within each pair, a small dispatch
experiment used the per-tile pilot threshold 0.005, a halo and a solar
MIS share of one. At 416 × 234, 24 iterations and four seeds per view,
the ratios of batched to serial GPU time were 0.935, 0.926, 0.932 at
two samples per iteration and 0.923, 0.920, 0.947 at four for the lake,
oblique view and ramp. Two additional odd-count lake pairs at
256 × 144 used five samples for 16 iterations. The median time ratio
over the 26 pairs was 0.925. The largest relative difference in mean
linear Y was 0.000203%.

With the ordinary guide settings, a separate pair of seeds at 1920 ×
1080 and two samples for 13 iterations gave 0.980 and 0.957 on the
lake and oblique view. At 960 × 540 and four samples for 16 iterations,
the coast, sea and pool gave 0.978, 0.965 and 0.997. These compare two
ways of scheduling reconnection. For the separate question of when to
use it, see [camera-dependent cost and variance](validation.md#water-regions-and-cost).

A failure between allocating the two splat images and the local
estimate used to leave a valid-looking first allocation. A smaller
queued job could reuse a missing or undersized second buffer.
[Storage preparation](../native/recon_storage.h) now checks both
capacities, clears the active ranges at first use in each job and
discards both on failure. [Fault injection](../tests/native/recon_storage.cpp)
stops each allocation and each clear in turn, then checks a smaller
job, reuse and repair of a partial pair.

One remaining limitation concerns the scheduler's estimate of the
part of the variance that scales with sample count. A splat crossing
into a tile with a different even to odd ratio changes the expected
values of the two half-estimates. Both schedules use this proxy.
With a constant one-band source on a 32 × 1 film, reconstruction radius
1.5 and 131,072 trials, a pixel with three samples next to a tile with
eight gave a proxy 1.63 times the measured value. Three pixels from
the boundary it was 0.995 times. The two halves are added at their
original weights in the actual film. Discarding later measurements
also has a cost. In a two-tile simulation with twice the path variance
during training, using only the first 16 measurement passes gave
1.60 times the final tile variance per sample. Including 64 later
passes gave 1.13 times. Keep accumulating measurements. These tests
characterize allocation error and cannot establish unbiasedness of an
entire renderer.

### Path guiding and rare samples

To check how scheduling interacts with training, we also let strict
Adaptive select the connection strategy with merging disabled. At
480 × 270 each image used 52 film iterations and 24 to 26 measurement
iterations. Each call requested one iteration. The number of camera
samples varied by tile. Water guide 11 and reconnection were enabled.
Six seeds ran in two groups (71659, 4321, 15361 and 81603, 71623, 5519),
reversing the order of treatments in the second group. T is the ratio
of median GPU time including measurements, excluding compilation.
V is the across-seed variance of signed linear RGB, weighted by
(0.2126, 0.7152, 0.0722) and divided at each pixel by
(0.04 + max(0, reference Y))². A four-seed PT run supplied the
independent reference. Values below one favor the new schedule.

| View | Batched / serial T | Batched / serial T × V | T × V with one seed omitted, range |
| --- | ---: | ---: | ---: |
| Coast | 0.922 | 0.632 | 0.530–0.709 |
| Lake | 0.948 | 5.004 | 0.929–7.374 |
| Oblique | 0.915 | 0.905 | 0.901–0.909 |
| Pool | 1.000 | 1.008 | 1.005–1.010 |
| Ramp | 0.924 | 1.035 | 0.897–1.102 |
| Sea | 0.912 | 0.712 | 0.677–0.756 |

Batches finished earlier in 32 of 36 pairs. On the lake a single
seed (71623) produced Y = 37.018 at (104, 144). The range in the last
column shows how much this changes the conclusion about error. In
the sea view the batched mean was 2.43% higher than serial, 2.93
paired standard errors. The distance from the independent PT
estimate was 1.21 standard errors. Neither estimate establishes
convergence in the tail.

As a control, we repeated the serial configuration with the same
seeds, exchanging the order of the groups. Median time ratios ranged
from 0.992 to 1.036. Even here the coast and ramp gave T × V ratios
of 2.432 and 2.334. One pixel contributed 61.5% and 50.0% of the
repeat's weighted variance in these two views. The lake, oblique,
pool and sea ratios were 1.046, 1.032, 1.004 and 0.890. Comparisons
based solely on one bright reflection can reverse between runs.

We replayed a different sea outlier at 960 × 540 with four samples
per iteration, forcing PT with reconnection and seed 46306. At
(755, 454) serial and batched luminance after 16 iterations were
1986.95 and 0.632. The first two iterations agreed in the surrounding
9 × 9 region. The first local difference appeared in iteration three.
The sixteenth iteration contributed 31782.08 and 1.013 respectively.
Disabling solar guiding alone reproduced this event. With directional
guiding disabled as well, the maximum channel difference across
the image was 9.54e-7 and relative L1 was 1.81e-11. Parallel insertions
and floating-point additions in the training table can change a later
proposal. Keeping each sample's random stream therefore does not
guarantee identical guided histories. Both paths retain these samples
at their original weight.

We tested two additional controls. For a low ray over a shore the
actual hit was at x = 41.229 while projecting onto a flat surface gave
x = 23.836 on dry land. Probing the major axis of the projected lobe
reduced Y on a particular lake pixel from 13.87 to 0.339, yet it
increased T × V on the coast by a factor of 6.02. The extra footprint
test stays off. Increasing the camera technique's relative MIS weight
for a delta chain ending at the sun helped the ramp. With batches and
a unit adjustment the T × V ratios relative to serial were 0.335,
0.972, 0.924, 0.954, 0.689 and 0.706 in table order. The coast took
14.1% longer and a separate ten-seed series with the adjustment had
a single lake sample account for 98% of image variance. This remains
an experiment for connection-only Adaptive (`SPECTRALGI_SOLAR_MIS=1`).
The release uses batches with both experimental controls off.

### Sun and sea on the first 0.5.0 candidate

In the six-seed development run the sea view was 2.432% brighter on
average with batches. Just 144 pixels around the solar disc accounted
for 2.240 percentage points of that difference. On the raw 480 × 270
film the projected sun is at (240, 191.84), counting upwards. Land
occludes the flat mirror direction at (240, 106.44). The visible
reflection is higher in the image.

We chose two rectangles on the development data, then paired 32 new
seeds on the first candidate with water dispersion and reconnection
enabled. We reversed launch order between successive groups of eight.
Adaptive ran 52 image iterations and 25 to 26 measurements. As a
control we forced three PT samples per pixel per iteration for eight
other seeds. We also reran the first four of those eight with both
directional and solar guiding disabled.

| Schedule | Pairs | T | T × V | Frame Y | Sun Y | Reflection Y | Remaining Y |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Adaptive | 32 | 1.013 | 0.480 | -0.0832% | +0.0732% | -2.6560% | -0.0989% |
| PT | 8 | 0.957 | 0.957 | -0.0000% | -0.0000% | -0.0001% | -0.0002% |
| PT, guides off | 4 | 0.962 | 0.962 | +0.0000% | +0.0000% | -0.0000% | +0.0000% |

T and V follow the definition above. Brightness differences are
changes in the mean of unclipped linear Y, relative to serial in
each region. Both rectangles span columns 234 through 245. The sun
covers rows 186 through 197 and the visible streak rows 112 through
126, inclusive. The last column excludes both. Resampling the 32
Adaptive pairs together, the 95% percentile interval for the
whole-frame change was -0.7895% to +0.6364%. With guides disabled,
the largest absolute channel difference was 1.467e-07.
One bright sample matters. At (376, 239) seed 1110055 alone takes
the serial image from a typical Y near 0.55 to 3409.79. This pixel
accounts for 35.46% of the serial weighted variance. Omitting one
pair at a time gives a range of 0.446 to 0.633 for Adaptive T × V.
Dropping the pilot weights gives 0.918 across all 32 pairs. In 43 of
the 144 tiles the weighted product increased. We retained every pair.
The display depth correction after this test left the offline GPU
program byte-for-byte identical.

This test compares two schedules with reconnection on. It cannot
establish unbiasedness or predict the benefit of switching it on.

### Cost of exporting glare for distant geometry

Headless playback of the window capture used DLSS quality index 0,
flags 9 and three blocks of 120 frames at each output size. In an
A/B/B/A comparison we discarded the first block at each resolution.
The median GPU time for bloom, including the extra 192 × 108 export,
changed from 0.2545 to 0.2635 ms at 1920 × 1080 and from 0.6560 to
0.6655 ms at 3840 × 2160. Median block means for the whole frame
were 20.84 and 20.68 ms, then 77.88 and 77.21 ms respectively.
This bounds the observed cost on one RTX 5060 Laptop GPU in a
stationary capture. Traversal and drawing distant chunks in Minecraft
are outside this timing.

## 2027-01-01 • Adaptive path selection under trees

The pilot for Adaptive can consume most of the budget for a short film
under a tree. A dry daylit canopy has many visible thin surfaces and a
large sky source. Local bidirectional tests bought little here. Reuse
the 96 × 54 water survey to count the first visible materials. The code
in [camera_coverage.h](../native/transport/camera_coverage.h) requires
at least 10% actual leaf hits and 0.5% unobstructed openings above the
horizon. Fewer than 2% of the rays can hit glass or show water. At most
1% can see emitters. Also require daylight above 0.5, the sun above the
horizon, and the camera in air. A miss, a generic alpha mask and the wood
of a leaf model do not count as leaves. Classifications use a pinhole
survey without reading any of the radiance samples.

[Fixed-time test](testing.md#selecting-camera-paths-for-a-still) on an
RTX 5060 Laptop GPU (621.47), 480 × 270, same build, same scene, same
transport. Switch Canopy paths off for A, on for B. Each arm has four
independent seeds in two groups. Pair the seeds across arms and run
A–B–B–A. The time cap is per seed after warmup. Compare signed raw
films with the mean of four other plain path films at 512 spp each
(1024 each for shade). Each relative error uses the absolute luminance
difference divided by the nonnegative reference luminance plus 5% of
its image mean, then averaged over pixels and trials. Variance is the
mean of unbiased per-pixel sample variances over the four films.

| Shot | Cap | First iteration ms A → B | Image iterations A → B | Y variance change | Relative error A → B |
| --- | ---: | ---: | ---: | ---: | ---: |
| Ginkgo shade | 12 s | 1694 → 34 | 89 → 730.5 | −57.3% | 17.65% → 11.34% |
| Dense grove | 6 s | 888 → 28 | 59.75 → 439.25 | −77.6% | 11.25% → 6.31% |
| Ginkgo fork | 6 s | 1036 → 32 | 55.5 → 374 | −88.3% | 16.36% → 9.37% |
| Fern close-up | 6 s | 563 → 20 | 124 → 835.5 | −59.5% | 3.63% → 2.62% |
| Fern in dim rain | 6 s | 540 → 557 | 127.75 → 123.75 | +0.8% | 4.10% → 4.15% |

The last row is a negative control. Both arms ran the ordinary tiled
pilot. The 6 s runs ranged from 5.98 to 6.04 s in mean GPU time.
Image iterations count completed film passes and exclude measuring
work. A change in iteration count alone cannot establish a change in
error. A finite camera-path reference shares implementation choices
with B and is itself noisy. Standard deviations of the four reference
image means were 0.010–0.039% of their respective means. These timings
say little about a long run on a rare caustic. Turn the shortcut off
for a direct comparison there. CPU, manual and forced strategies keep
their own estimators.

### Separating geometry, light and the print

The [garden](../examples/ginkgo/README.md) checks both its authored
elements and exported geometry. The seed 37 layout has 1,137 connected
wood blocks, 2,796 sprays, 30,756 double-sided fan cards and 67,104
support faces on those sprays. The test follows final block writes,
model rotations and the painted stem at the bottom of each card. A
separate capture test checks the multiplicity at each support, the
actual corners and the surface labels across solid and cutout layers.
For two versions of Sodium, changing the layer of the supports left the
same wood and leaf scattering labels.

At 1600 × 900 and 128 samples, compare the garden's `bough` capture
under one exposure. Moving only the cloud field 280 blocks along the wind
left a break behind the moon. The measured near-lamp box is x=342..565,
y=644..818 in the developed PNG. It contained 4,223 pixels with all three
channels at least 235. Lowering the actual lantern by three stops removed
them, but also reduced the 95th percentile of encoded luma over the
foliage (x=0..571, y=0..504) from 109.4 to 63.3. A full-frame logarithmic
shoulder on its own reduced lunar texture contrast. Keeping the light
source and applying a foreground curve with `LanternPrint` removed those
bright pixels with foliage at 108.9. The standard deviation over the lunar
patch (x=1039..1072, y=413..448) changed from 9.9 to 10.0. These are
appearance checks on the 8-bit print. They say nothing about path
convergence or absolute lunar radiance. The curve lives in the optional
example. It leaves the EXRs intact.

### Related design choices in Unreal Engine 5.9

| Reference | What to inspect in SpectralGI |
| --- | --- |
| [Epic's texture streaming overview](https://dev.epicgames.com/documentation/en-us/unreal-engine/texture-streaming-overview-for-unreal-engine) | View-dependent requests, a budget and priorities. [DetailAtlas](../src/main/java/dev/spectralgi/DetailAtlas.java) holds a 128 px fallback and complete selected triplets. Indirect rays can see off-camera blocks, so facing only biases priority. |
| [Instanced meshes](https://dev.epicgames.com/documentation/unreal-engine/instanced-static-mesh-component-in-unreal-engine?lang=en-US) | Split shared geometry from placement. Require exact triangle reconstruction and preserve individual tint, material and face queries. See [shape-changing leaves](materials.md#shape-changing-leaves). |
| [Material instances](https://dev.epicgames.com/documentation/en-us/unreal-engine/instanced-materials-in-unreal-engine) | Compile a parameterized parent once and vary a small set of parameters per instance. SpectralGI evaluates the [material graph](extensions.md#author-a-material-once) while baking the texture. Camera, shadow and photon rays all read the resulting maps. |
| [Single Layer Water](https://dev.epicgames.com/documentation/unreal-engine/single-layer-water-shading-model-in-unreal-engine) | Classify the relevant work before launching a special pass. Here the offline camera survey also sees through glass. The [renderer](water.md#choosing-a-photo-estimator) traces transport including submerged paths. The survey has no authority to reject a ray or truncate a path. |
| [Sky Atmosphere](https://dev.epicgames.com/documentation/en-us/unreal-engine/sky-atmosphere-component-in-unreal-engine) | Separate atmospheric transport tables and the image of the light source. Compare the [sky](daylight.md) with the [lunar display response](../native/atmosphere/lunar_print.h). Changing a print cannot change the irradiance of a surface. |

These comparisons describe design decisions. The timings in this log are for SpectralGI running on its own test scenes. There is no Unreal runtime dependency or cross-engine speed claim.

### Reading a surface on a shadow or photon path

The live RGB [shadow test](../native/live/lighting.cuh) and
[solar photons](../native/live/photons.cuh) use
`unpack<SurfaceRead::Transmission>`. Shading at the opaque receiver
happens later. The solar walk still needs the actual plane, contact,
upper triangle, foam coverage, thin-film colour, pane relief and frost.
The early return for a tinted frame is **after** decoding its coverage.
[The host test](../tests/native/transmission_read.cpp) checks 180,224
pairs including contacts, dry and wet panes, filters and a wake tile.

The following development experiment isolated just that read on one
fixed live RGB program. Both arms used the same experimental solar
launch, the two light samplers and the same queue. A third arm outlined
the BSDF evaluator and a fourth did both. Each ran the seven scenes
then repeated them in reverse program and scene order. Use
[StageScan](../tools/qa/StageScan.java), 194 frames, first third warmup,
flags 783, five scattering events, grid 320, 960 × 540 to 1920 × 1080
with DLSS on an RTX 5060 Laptop GPU. Times are means of two GPU
percentiles per scene, in ms.

| View | Full p50 | Short read p50 | Full p90 | Short read p90 |
| --- | ---: | ---: | ---: | ---: |
| Shallows from above | 17.69 | 17.38 | 19.95 | 19.19 |
| Submerged shelf | 19.93 | 19.75 | 21.83 | 21.71 |
| Window | 25.97 | 25.40 | 27.86 | 28.62 |
| Pier | 15.71 | 15.61 | 17.80 | 17.64 |
| Cabin | 22.57 | 21.81 | 25.37 | 23.89 |
| Harbour | 16.10 | 15.92 | 18.01 | 17.85 |
| Garden, below canopy | 23.22 | 22.70 | 25.80 | 25.12 |

The average of the seven p50 changes was −1.74%. The p90 rose in the
window shot. Small differences can be clock variation. In eight other
paired readbacks of 384 frames at 480 × 270 the largest mean absolute
difference in the temporal mean of linear luminance was less than
0.000003% of the corresponding frame mean. Use pre-history output for
this check. A snapshot of the DLSS display also includes frame timing.

Outlining `evalBsdf` saved some first-link time. The combined experiment
used a 4,818,408-byte fixed module and first prepared the program in
47.7 s. The short read alone used 6,227,260 bytes and 76.7 s. In that
experiment the combined version increased the two walks' live state
from 512/544 to 608/608 bytes and saved only 0.70% averaged across the
seven views. Kept the short read with inline BSDF evaluation.

### Where a water photon lands

In [the interactive map](../native/live/photon_launch.cuh) the core
centre uses the horizontal coordinates of the eye plus two blocks
along the camera. The map centre still looks ahead nine blocks. A
10-block interval at most 1.9 times as dense along each axis costs
samples on either side. The projected flux follows the actual
stratum area, including any rounding when dividing the three
intervals. This leaves the footprint, number of rays, radius and
memory allocation alone. The grid check covers 21,896
configurations, including sub-threshold grids and very uneven splits.

A receiver two blocks below the launch plane shifts the important
part of the square by two times the cotangent of the solar elevation.
At low sun a porch view regressed by 16.3% in region variance.
The concentration now falls smoothly to zero as that shift goes
from two to five blocks. A high viewpoint had a different failure.
The target under the camera covers little of the picture. Restore
uniform spacing when separation from the surface increases from
five to seven and a half blocks. Use the existing water index for
this test, including a nearby level if the pool is terraced.

Kept [pre-history samples](../tests/TransportVariance.java) at
480 × 270 for 384 frames in eight views and 384 × 216 for 256 frames
in seven more after 32 warmup frames per view, RGB,
five bounces, 320 × 320 photons. Temporal power of the mean of
16 × 16 blocks of compressed luminance changed by −71.4% looking
down, −36.0% underwater, −59.0% in the bay and −19.3% at the channel.
With 16-frame averaging the changes were −64.9%, −25.0%, −52.1%
and −14.4%. Eleven other views changed by less than 0.1%.
The largest absolute change of frame mean linear Y was 0.082%.
The finite-radius estimator remains biased. Averaged energy alone
cannot establish local accuracy.

A separate sweep at 320 × 180 varied the vertical solar direction
from 0.32 through 0.99 for 192 frames each in eight scenes. With only
the sun correction, 27/88 cases improved by over 5% on the 16 × 16
measure and 4/88 regressed by over 5%, all at the elevated arrival.
The height correction retained the 27 improvements and removed all
four regressions. The worst increase was 4.0% in the bay. The
largest absolute change in mean linear Y was 0.24%. These runs
isolate variance, with presentation and frame interval excluded.

### Animated frames at high resolution

[The animation callback](../src/main/java/dev/spectralgi/SpectralClient.java)
uses a read-only window into the current upload, with the sheet's
stride. A 1024-wide vertical strip can also use one contiguous copy.
A deferred frame still needs ownership until reference accumulation
ends. A borrowed window never survives its callback. The renderer
keeps its own snapshot bytes and the CUDA upload is always fenced.
The [JNI bounds check](../native/host.cpp) includes every gap except
the one after the final row. Equal outer rows can be skipped without
changing the animation clock.

There were two independent costs on the renderer side.

* On a regular atlas eight consecutive 1024 × 1024 updates could
  request 32 MiB of pinned pages. The same ring now receives at most
  1 MiB per request from this path. Other uses of that ring can have
  larger high-water marks. In a sweep of up to eight simultaneous
  frames, trying 1, 2 and 4 MiB slices in both orders, 1 MiB with
  contiguous copies did best. Using two 2 MiB slots made 512 × 512
  updates wait.
* In a live high-resolution pool, a colour edit could resend all
  three maps. [Residency](../native/texture_residency.h) now keeps the
  subset of edited slots that need the paired material maps. A colour
  animation on either side of a simultaneous detail upload leaves the
  latter's mask intact. A new slot or a rebuilt table still publishes
  every map.

[AtlasTime](testing.md#cost-of-updating-animated-blocks) on the same
RTX 5060 Laptop GPU. Compare checkpoint builds within 0.6 development
in A B B A order. Packed A predates the animation changes. Wide A
already accepts the source stride and resends all three resident maps.
Each arm has two runs, each with 96 measured frames per case (80 wide)
after 20 warmups. Values are the average of two p50 or p95 frame
times in ms including a 32 × 32 render and a blocking linear readback.
The inputs are prepared direct buffers. This omits both the former
game-side copy and the vanilla texture upload.

| Atlas | Frame size × count | A p50 | B p50 | A p95 | B p95 |
| --- | --- | ---: | ---: | ---: | ---: |
| Pool | 128 × 8 | 0.465 | 0.353 | 0.655 | 0.518 |
| Pool | 512 × 8 | 3.332 | 1.608 | 3.955 | 1.943 |
| Pool | 1024 × 8 | 13.320 | 7.562 | 15.059 | 8.747 |
| Pool, wide | 1024 × 8 | 13.574 | 8.161 | 15.939 | 10.587 |
| Plain | 128 × 4 | 0.298 | 0.310 | 0.506 | 0.516 |
| Plain | 512 × 8 | 1.137 | 1.142 | 1.550 | 1.492 |
| Plain | 1024 × 8 | 6.581 | 5.425 | 7.030 | 6.082 |

The small plain-atlas cases show little benefit, with some increases.
The 4096 × 2048 benchmark reserves 1536 more rows for the pool case
and references the complete block area. A more selective view can be
cheaper. Do not extrapolate these differences to an entire game frame.

[LiveMaterialTest](../tests/LiveMaterialTest.java) exercises the bottom
right of a sheet, bad strides, short buffers and the final pixel.
[ReferenceDeltaTest](../tests/ReferenceDeltaTest.java) samples the fifth
slice after overwriting the source, using the RGB and spectral modes.
[LiveDetailTest](../tests/LiveDetailTest.java) mixes changes to the
base and detail planes on the GPU. The [cache test](../tests/native/texture_residency.cpp)
covers duplicate edits, both orderings and compaction.

### Inspecting the generated tree and a third-party ZIP

[Evening Ginkgo's optional study](../examples/ginkgo/README.md#follow-a-leaf-to-its-trunk)
recovers the foreground tree by walking the actual block writes back to
their foundation. The exporter requires the captured UVs to map to exact
copies of the source colour tiles. It keeps the captured inset and corner
positions. A browser uses a directional preview and a small shadow map.
The wind-280 bough capture gave 12,373 quads and 3,421 double-sided
cards. The study can isolate the nine blades on a single card, the four
joints of the terminal shoot, its parent arm and the whole tree.

A radius threshold crossing a diagonal blade could expose one isolated
texel for a single step. Delay each early blade pixel until its first
four-connected neighbour appears. The reveal map is auxiliary. Both
the original and the augmented generator produced byte-identical ZIPs
for the four sizes. Replaying 101 integer percentages at each size and
both leaf colours gave 808 connected masks. The exporter also checks
the four-connected components at every possible new minimum. A fresh
component must contain a texel with no earlier neighbour.

[The pack inspector](../tools/materials/README.md#inspect-a-resource-pack-before-loading-a-world)
reads only headers and JSON before a game is started. A matching client
log later supplies the actual dimensions for the whole-row calculation.
Eleven isolated launch logs agreed on companion count and detail layout.
With 299 eligible 1024 px tiles and a 4096 × 2048 base, a 1 MiB budget
allowed zero tiles. A 48 MiB budget allowed four. Automatic selection
allowed twenty. The pack also names a specular file directly in a model.
Removing both companions indiscriminately would hide that texture.
The mixed-size test had 39 eligible sprites, 32 slots of 256 px and
room for two complete 1024 px squares in a 24 MiB row. An animated
4096 px sheet with 1024 px frames kept its timeline, beside nine
static candidates and eight 1024 px slots in a 96 MiB pool. These byte
counts concern the three extra planes before GPU page sharing.

## 2027-01-01 • SpectralGI 0.6.0 release checks

Built the Windows release from Git tree
`2696999480744330bd90dae54146f18a4faba4877f0c2313fb27c5984cc69b28`.
The clean device build compiled 35 programs. A host toolchain path
needed correction after that step. On resumption the device build
found all 35 cached. Checked all 11 cache entries against the libraries
and modules in the JAR. The release contains 404 classes. Its SHA-256 is
`37900f43160efdac4059fb9cd3007bb2eda348d4136852216830d661dc53ebc0`
(136,163,400 bytes).

All 404 classes matched the last development build, as did the offline
module. The live module, post-processing program, host and DLSS libraries
differed. Repeated validation using the sealed archive. The full native
and JVM suite passed 337 of 337 checks with all modes and Ray
Reconstruction, using bough, bay, window, frond and shelf captures.
The separate bridge probe passed, as did all five checks in a targeted
GPU run covering material uploads, detail, sprite emitters and reference
updates. Those checks overlap the larger suite. The Python tests passed
64 of 64. An isolated installation of 0.5.0 followed by two installations
of 0.6.0 left exactly one active renderer and a byte-identical backup
of the 0.5.0 JAR.

Converted the 3840 × 2160 signed linear outputs from an older render.
The original beauty pass had 2,209,239 pixels with negative red and
the denoised pass had 1,601,979. In the additional RGB export no pixel
had a negative component. The largest channel values were 35.727 and
35.093, respectively. The maximum absolute error relative to nonnegative
input luminance was below 1.4e-6. EXR, PFM and NumPy arrays gave the
same float values after accounting for storage order. Keep signed film
for accumulation, reconstruction and compositing.

The [release measurements](validation.md#spectralgi-060) separate
process memory, replay time and offline error at equal time.

### Final scope of the 0.6.0 measurements

The release record includes 20 independent game launches for memory,
22 RGB replay comparisons and five same-build panel switches. Two
game launches also checked the three uploaded 1024 px maps against
the selected glaze. The fixed pier and dense canopy pairs changed sign
with run order. The table in [validation](validation.md#live-water-leaves-and-panel-reuse)
keeps those results. A separate spectral series was stopped partway.
Earlier offline transport studies retain the build labels recorded
with those studies. The Skantos photographs and Gaussian scenes use the
film production renderer and have separate credits.
