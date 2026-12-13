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
