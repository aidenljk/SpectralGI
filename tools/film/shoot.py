"""Takes for the films: drives a game started with the film director (src/main/java/dev/spectralgi/Film.java).

python shoot.py <game> start [--share] [-Dspectralgi.KEY=VALUE ...]
                                       starts the game hidden on the throw-away game directory <game> (its save
                                       "journey") and waits until the director is ready; the options go to the JVM
                                       (-Dspectralgi.maxWidth=1707 -Dspectralgi.adaptive=false: the size traced
                                       without DLSS, fixed at what DLSS quality mode traces for 2560 x 1440).
                                       Refuses while another Minecraft runs on the machine unless --share is given.
python shoot.py <game> NAME [NAME...]  queues shots/NAME.shot (or a path to a script), waits for each take, prints its
                                       summary and writes <game>/control/out/NAME-sheet.jpg (eight frames)
python shoot.py <game> quit            ends the game after its current shot
python shoot.py <game> end             puts <game>/backup-end (DIM1 and level.dat: the End with its dragon alive) back
                                       into the save; takes that kill the dragon need it again. The game must not run.

<game> is never a real game directory: the director runs server commands as an operator and moves the player.
The takes are <game>/control/out/NAME/NAME.mkv (2560 x 1440, 24 fps, RGB), with frames.csv and summary.txt.
"""
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

import cut

SHOTS = Path(__file__).resolve().parent / "shots"


def ready_count(game):
    log = game / "control" / "film.log"
    return log.read_text(encoding="utf-8", errors="replace").count(" ready: ") if log.exists() else 0


def games():
    """The Java games on this machine: [(pid, the film control folder its director reads or None)]. The launcher passes
    the JVM options in an argument file, so the command line alone does not show them."""
    query = ("Get-CimInstance Win32_Process | Where-Object { $_.Name -match '^javaw?[.]exe$' } | "
             "ForEach-Object { \"$($_.ProcessId)`t$($_.CommandLine)\" }")
    out = subprocess.run(["powershell", "-NoProfile", "-Command", query], capture_output=True).stdout.decode("utf-8", "replace")
    found = []
    for line in out.splitlines():
        pid, _, command = line.partition("\t")
        text = command
        for arg_file in re.findall(r"@(\S+\.args)", command):
            try:
                text += " " + Path(arg_file.strip('"')).read_text(encoding="utf-8", errors="replace")
            except OSError:
                pass
        if not re.search(r"net\.minecraft|fabricmc|--gameDir", text):
            continue                                    # some other Java program (an offline render, a launcher)
        control = re.search(r"spectralgi\.film=\"?([^\s\"]+)", text)
        found.append((int(pid), Path(control.group(1)) if control else None))
    return found


def running(game):
    """Whether a game with the film director of this game directory is running."""
    control = (game / "control").resolve()
    return any(c is not None and c.resolve() == control for _, c in games())


def start(game, extra):
    if running(game):
        raise SystemExit("a game with this director is already running: python shoot.py <game> quit")
    others = [pid for pid, control in games() if control is None]
    if others and "--share" not in extra:
        # 8 GB of video memory do not hold two path-traced games, and a take's GPU times would include the other game
        raise SystemExit(f"another Minecraft is running (pid {', '.join(map(str, others))}): it would share the GPU with the takes. "
                         "Close it, or add --share to start anyway.")
    extra = [o for o in extra if o != "--share"]
    before = ready_count(game)
    (game / "control").mkdir(exist_ok=True)
    options = ", ".join(f"'{o}'" for o in (f"-Dspectralgi.film={game / 'control'}", f"-Dspectralgi.filmFfmpeg={cut.FFMPEG}.exe", "-Xmx6G",
                                           "-Dspectralgi.liveEntityRange=96", *extra))
    command = (f"& '{cut.REPO / 'tools' / 'instance' / 'Launch.ps1'}' -World 'journey' -GameDirectory '{game}' -Width 2560 -Height 1440 "
               f"-JvmOption @({options})")
    with open(game / "control" / "game-stdout.log", "w") as log:
        subprocess.Popen(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", command], stdout=log, stderr=subprocess.STDOUT,
                         creationflags=subprocess.CREATE_NO_WINDOW)
    for _ in range(240):
        if ready_count(game) > before:
            print("ready")
            return
        time.sleep(1)
    raise SystemExit("the director did not report ready within 4 minutes (control/game-stdout.log, logs/latest.log)")


def quit_game(game):
    for _ in range(3):                      # one request ends one game
        if not running(game):
            break
        (game / "control" / "quit").touch()
        for _ in range(60):
            if not (game / "control" / "quit").exists():
                break
            time.sleep(1)
        for _ in range(60):
            if not running(game):
                break
            time.sleep(1)
    (game / "control" / "quit").unlink(missing_ok=True)
    if running(game):
        raise SystemExit("the game did not end: see control/film.log and logs/latest.log")


def take(game, name):
    script = Path(name) if Path(name).suffix == ".shot" else SHOTS / f"{name}.shot"
    name = script.stem
    control = game / "control"
    outcomes = {kind: control / "done" / f"{name}.shot{suffix}"
                for kind, suffix in (("complete", ""), ("rejected", ".rejected"), ("failed", ".failed"))}
    for old in outcomes.values():
        old.unlink(missing_ok=True)
    (control / "inbox").mkdir(exist_ok=True)
    pending = control / "inbox" / f"{name}.shot.tmp"
    shutil.copyfile(script, pending)
    pending.replace(control / "inbox" / f"{name}.shot")          # the director never sees half a script
    for _ in range(1800):
        outcome = next((kind for kind, marker in outcomes.items() if marker.exists()), None)
        if outcome:
            break
        time.sleep(.5)
    else:
        raise SystemExit(f"{name}: no result after 15 minutes")
    if outcome != "complete":
        raise SystemExit(f"{name}: shot {outcome}, see control/film.log")
    for raw in outcomes["complete"].read_text(encoding="utf-8-sig").splitlines():
        fields = raw.split()
        if len(fields) >= 2 and fields[0] == "name":
            name = fields[1]
    lines = [l for l in (control / "film.log").read_text(encoding="utf-8", errors="replace").splitlines() if f" {name}: " in l or "rejected" in l or "failed" in l]
    print("\n".join(l[:300] for l in lines[-3:]))
    video = control / "out" / name / f"{name}.mkv"
    summary = video.with_name("summary.txt").read_text(encoding="utf-8")
    if "ffmpeg_exit=0" in summary and video.exists():
        frames = int(cut.run([cut.FFPROBE, "-v", "error", "-count_packets", "-select_streams", "v:0", "-show_entries", "stream=nb_read_packets",
                              "-of", "csv=p=0", video]).stdout.decode().strip().strip(","))
        step = max(1, (frames - 1) // 7)
        cut.run([cut.FFMPEG, "-hide_banner", "-loglevel", "error", "-y", "-i", video, "-vf", f"select='not(mod(n\\,{step}))',scale=960:-1,tile=4x2",
                 "-frames:v", "1", "-q:v", "3", control / "out" / f"{name}-sheet.jpg"])
        print(f"{name}: {frames} frames, sheet {control / 'out' / (name + '-sheet.jpg')}")


if __name__ == "__main__":
    game, what = Path(sys.argv[1]).resolve(), sys.argv[2:]
    if what[0] == "start":
        start(game, what[1:])
    elif what[0] == "quit":
        quit_game(game)
    elif what[0] == "end":
        if running(game):
            raise SystemExit("the game is running: python shoot.py <game> quit")
        save = game / "saves" / "journey"
        shutil.rmtree(save / "DIM1")
        shutil.copytree(game / "backup-end" / "DIM1", save / "DIM1")
        shutil.copyfile(game / "backup-end" / "level.dat", save / "level.dat")
        print("the End is back as it was before the dragon fell")
    else:
        for name in what:
            take(game, name)
