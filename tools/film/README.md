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
