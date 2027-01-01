# Films

Three films, each from its own script. Their sources (takes, renders, music) and masters are not in the repository.

| Film | Script | Picture |
| --- | --- | --- |
| *Where the Light Reaches* (光之所及), 2:00 | `microfilm.py` | third-person takes of the real-time renderer, recorded in the game |
| *Measured Light* (光的刻度), 1:26 | `promo.py` | offline renders only: the five cinema shots of `tools/promo/showcase` and stills of the short film's locations |
| *How Light Travels* (光如何传播), 3:01 | `tech.py` | diagrams drawn in a browser (`tech/`), with renders and measured numbers |

Music: 'Precipice', 'Discovery' and 'Aphelion' by Scott Buckley, CC BY 4.0 (www.scottbuckley.com.au); the films and
the site credit them. `cut.py` is the editor underneath all three (cuts, dissolves, moves over stills, titles, music,
a voice); it writes a 2560 x 1440 master and 1080p copies for the site (H.264 and AV1, at most 25 MiB each).
`site.py` puts those copies, posters, the gallery and the loop of the first screen into the site.

## Takes in the game

`Film.java` is a director inside the mod (`-Dspectralgi.film=<control folder>`): it takes over the game clock (24
frames per game second whatever a frame costs), places and moves the player from a script, moves the camera along
keys and pipes every frame to ffmpeg. Its header documents the script language; `shots/` holds the scripts of the
films. The player is path traced like the terrain (`set traced player`), other entities stay the game's own.

```
python shoot.py <game> start            # a throw-away game directory with the save "journey", never a real one
python shoot.py <game> 01-dawn 02-cherry ...
python shoot.py <game> quit
```

The save is an ordinary world of Minecraft 1.21.1 with the seed -4526106595857348424 (default world type, commands
allowed); the scripts hold the coordinates and place their own props. `backup-end/` next to it is the End before the
dragon dies, which `python shoot.py <game> end` puts back for another take of `14-fall`. `shoot.py start` refuses
while another Minecraft runs on the machine (`--share` overrides): the takes record GPU times.

Things the scripts rely on:
- Exposure is locked or given per shot; a take starts after its pre-roll, when history and exposure have settled.
- `14-fall`: the game draws the dragon's death rays as untextured triangles, which the tracer does not capture. An
  invisible block display of a froglight (`view_range:0`) rises with the dragon and grows with the rays: a light prop.
  Entity selectors no longer find the dragon once its health is 0.
- `t1-rr` / `t1-raw` are one walk with DLSS Ray Reconstruction and with `set denoiser 0`, for the walkthrough's wipe.
  Start the game with `-Dspectralgi.maxWidth=1707 -Dspectralgi.adaptive=false` for `t1-raw`: without DLSS the tracer
  otherwise renders at most 1280 wide and adapts the width to its time budget, and the raw frame should be the
  1707 x 960 that Ray Reconstruction receives.

## Stills and figures

`at T snapshot NAME` in a script writes the frame's scene for the offline renderer (`shots/st-*.shot` and
`05-village.shot` take the ones of the stills); `tools/promo/PromoRender.java` renders it (`-Ddenoiser=NONE`, `-Dsamples=N` for raw figures). `SPECTRALGI_ADAPTIVE_TILES=<file>` makes an Adaptive
render write its final tile decisions, `SPECTRALGI_RECONNECT=0` switches wavelength reconnection off.
`tech/figures.ps1` renders what the walkthrough's figures need (the convergence series and the reconnection runs at
equal time; idle machine); `tech.py` collects the renders and their numbers into the page's `assets/`.

## The walkthrough

`tech/tech.js` draws every frame on a canvas from the film time alone, `tech/scenes.js` holds the scenes,
`tech/script.json` the narration: one entry per sentence with its start and end, paced for a voice (at most about
4.8 Chinese syllables or 2.9 English words a second, 0.8 s between sentences). The picture follows those times and
shows the sentences as subtitles, so a voice can be recorded later without a new cut. To re-pace a chapter, change
the times in `script.json` and the points of its `warp()` in `scenes.js`; the animation itself stays as it is.

```
python tech.py --script <out>                                  # narration.zh-CN.md, narration.en.md, .srt
python tech.py <renders> <stills> <takes> Aphelion.mp3 <out> --lang zh  # subtitles and music
python tech.py <renders> <stills> <takes> Aphelion.mp3 <out> --lang zh --voice take.wav --no-subs
```

`node tech/capture.cjs --lang zh --w 1280 --assets <out>/assets --times 12,40,96 --out <dir>` renders single frames
for checking. Needs node with playwright-core (`NODE`, `NODE_PATH`) and Chrome (`CHROME`).

## Colour

Every conversion from RGB to YUV in `cut.py` names BT.709. ffmpeg's default is BT.601; a file converted that way and
tagged BT.709 plays with greens about 12% too dark and reds too strong (measured on flat patches).

### Checking a take

The director accepts `out png`, `out video`, `out both` or `out none`
(timings and scripted actions only). A leading `#` or a trailing `#` followed
by whitespace starts a comment. Tags such as `#minecraft:logs` and quoted
command arguments are preserved. Use a single component for shot and
snapshot names. The script is parsed before any of its commands run.

After a `player` teleport with absolute X and Z, setup waits for the
destination chunk and eight neighbours in the selected dimension before
sending the next command. This covers a nearby build that crosses a seam.
For a more distant prop, put `loaded X Z` before its `run` command.
It waits for that specific column within the loaded area. A timeout
after 60 seconds fails the take before the next operation. Relative
teleports keep command order without an automatic destination check.
Use a bare vanilla name or a namespaced ID with `dimension`.
During a take the local spectator operating the camera is excluded from
live geometry and snapshots. A visible third-person player is still an actor.

`at 0.5 find stone 18` counts matching blocks in loaded sections inside a
sphere of radius 18 centred at the player's block. The log lists the closest
16 positions, including ties in scan order. A zero radius inspects just the
player's block. Omit the radius for 96 blocks. `caverns` scouts floors at
depth, so its radius is horizontal. It scores floors up to Y=55 with
five through forty clear blocks below a solid roof. A roof can lie
above the floor search range. `map [RADIUS]` and `floor [RADIUS]` write
a square surface or underground plan into the take directory. The
defaults are 24 and 20. These searches only inspect loaded chunks.
The plans clip extreme radii to the client view envelope. The player
is `@`, missing chunks are `?`, lava is `!` and water is `~`.
Digits and letters report levels relative to the player's feet,
with `0` on the same level, `1` one above and `a` one below. The
second grid in `floor.txt` reports headroom, with `+` for ten or more.

`set heightFog 0.008,64,4,0.65` puts a layer over the water in both live
walks. The arguments are base extinction per block, absolute base Y, scale
height and the Henyey–Greenstein mean cosine. Keep them in a single token.
`set heightFog off` clears the layer for this take. The next take uses
the game settings unless it supplies an override. Snapshots retain the
effective values.

`set fogVolumes 4,63.5,9,2.4,.9,1.6,.08|6,64,9,2,1,2,.04` sets two
[local clouds of droplets](../../docs/extensions.md). Each group has the
centre in world coordinates, the X/Y/Z radii and peak extinction per block.
Keep the groups in one token. Use `set fogVolumes off` to clear this take's
list. Extensions run afterward and can still add their own puffs.

`set cloudIce 0.5` switches the volumetric layer to ice with half its
extinction from smooth crystals. Use `set cloudIce 0` for rough ice and
`set cloudIce off` to return to the liquid radius. Like other weather
settings, this selection carries over to the next take in the same game.

The encoder accepts one fixed framebuffer size. The final video replaces
the previous take after all frames arrive and FFmpeg exits successfully.
Look for `done/NAME.shot` on success, `.shot.rejected` for a parse error
and `.shot.failed` for a recording failure. In the last case inspect
`control/film.log` and the shot's `ffmpeg.log` before retrying. PNG frames,
snapshots and logs can already exist if a later frame fails. A previous
MKV by itself does not establish that the latest recording succeeded.

### Reproducible spectrum settings

Use `set spectrum full`, `balanced`, `fast` or `rgb` in a shot. The same setting
works after `at SECONDS`. It applies to the next render and expires at the end of
the shot, including on a recording failure. A graphics pack that requires a
spectral walk still takes precedence over `rgb`. Reference rendering always
uses the full walk when spectral transport is active.

Use `set reference on` for a progressively accumulated take. `at 2 set
reference off` switches back two seconds into the shot. The previous
reference setting returns after the take, including on failure. The last column
of `frames.csv`, `reference_spp`, reports the number of accumulated
samples for each reference frame. Other frames have zero in this column.
A static take can change `ev` and `exposure` without losing its average.
Lighting edits, changed geometry, camera motion and resolution changes
restart the average. Preroll can contribute samples before frame zero.

The `settle S` wait starts after setup. The number of resident sections
must stay stable for S seconds and the upload queues must drain. A single
off-screen edit still needs to finish. Its rebuild cooldown alone no longer
restarts the entire wait. The director logs a warning if the scene has not
settled after 120 seconds. During this wait only, `-Dspectralgi.filmLoadScale=N`
(default 5, range 1–8) scales secondary submissions and upload budgets.
The limits are 48 submissions and 32 uploads per frame. Zero secondary
builds still means disabled. Use 1 to retain normal gameplay budgets.
Pre-roll and recording always use normal budgets.

A `snapshot` is saved after rendering its target frame. At 24 fps,
`at 0.25 snapshot wake 10` captures frame 6 and requests 10 chunks
around the player. The first frame at or after the requested time wins.
Negative times use preroll. A time-zero still always uses recorded frame
0, including with zero preroll. In `film.log` each saved scene lists the
actual script time and the frame number or preroll status.

The last column of `frames.csv` reports the transport mask passed to the
renderer for that frame (zero if no traced frame was presented). Check bit
1024 for a spectral walk. The `flags` and `cache` fields in `summary.txt`
describe requested settings. The final `transport` field records the last
render, including overrides. Use `quit` to end a batch after its last shot.

### Checking a finished camera take

From the repository root, supply the completed script in `control/done`.
The audit loads its stills and scene files, checks the frame times and
compares each recorded snapshot position to the matching CSV row. A
negative timestamp has no video row, so the audit only loads that scene.
Use a camera rail with view bobbing off to check positions.

```powershell
$jar = "build/libs/spectralgi-0.6.0.jar"
javac --release 21 -proc:none -cp $jar -d build/shot-tests tests/DirectedCaptureTest.java
java -Dfps=24 -Dtransport=1037 -cp "build/shot-tests;$jar" dev.spectralgi.DirectedCaptureTest $completedScript
```

The example tests full wavelength transport with GI, dispersion and a
denoiser enabled. Omit `-Dtransport` for mixed-mode takes. The tolerance
defaults to 0.001 blocks, accounting for three-decimal CSV coordinates.
The audit also compares exposure and the camera's forward direction on each
snapshot. Set `-DcameraTolerance` in blocks and `-DangleTolerance` in degrees
(default 0.01) for intentional view motion. Add `-Ddisplay=true` to require
a recorded daylight grade and haze settings for `live --look captured`.
The video check covers the file and encoder status. Use FFprobe when
validating the decoded frame count.
