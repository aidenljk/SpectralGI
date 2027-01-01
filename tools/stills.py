"""Serial headless stills with a pause file, per-take logs and verified continuation.

Run python tools/stills.py plan.json run. The working directory, checkpoint
and every image stay next to the plan in <plan-name>-output. See docs/testing.md.
"""
from __future__ import annotations

import argparse
import contextlib
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import time

PAUSE = "pause.request"
REPORT = "queue.json"
PAUSED = "[SpectralGI] photo paused "
PROGRESS = re.compile(r"\[SpectralGI\] render [^:]+: (?:resumed at )?(\d+) samples, (.*)")


@contextlib.contextmanager
def exclusive(root: Path, name: str = "runner.lock"):
    """The OS releases the lock even if the runner is interrupted."""
    with (root / name).open("a+b") as lock:
        lock.seek(0)
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB, 1)
        except OSError as e:
            raise RuntimeError(f"Another process owns {root / name}") from e
        yield


def save(root: Path, state: dict):
    tmp = root / (REPORT + ".new")
    with tmp.open("w", encoding="utf-8") as f:
        json.dump(state, f, indent=2, ensure_ascii=False, allow_nan=False)
        f.write("\n")
        f.flush()
        os.fsync(f.fileno())
    # A concurrent status reader can briefly deny a rename on Windows.
    # Keep the previous complete state visible until the swap succeeds.
    for attempt in range(7):
        try:
            os.replace(tmp, root / REPORT)
            break
        except PermissionError:
            if attempt == 6:
                raise
            time.sleep(.025 * 2**attempt)
    if state.get("gallery"):
        # A busy or read-only HTML page may not interrupt a long take.
        try:
            from stills_gallery import write
            write(root, state, read_report)
        except (OSError, ImportError, ValueError, KeyError) as e:
            print(f"Could not update the optional gallery: {e}", file=sys.stderr)


def inputs(plan: Path) -> tuple[dict, Path, dict, str]:
    """Fingerprint the resolved inputs, including the executable jar and local packs."""
    settings = json.loads(plan.read_text(encoding="utf-8-sig"))
    if settings.get("version") != 1:
        raise ValueError("Expected a version 1 stills plan")
    if settings.get("gallery") not in (None, "zh", "en"):
        raise ValueError("Use zh or en for the optional gallery")
    digest = hashlib.sha256()
    digest.update(json.dumps(settings, sort_keys=True).encode())
    files = set()

    def source(name):
        p = (plan.parent / name).resolve(strict=True)
        if not p.is_file():
            raise ValueError(f"Expected a file at {p}")
        if p not in files:
            files.add(p)
            with p.open("rb") as f:
                h = hashlib.sha256()
                for block in iter(lambda: f.read(1 << 20), b""):
                    h.update(block)
            digest.update(h.digest())
        return p

    jar = source(settings["jar"])
    jobs = {}
    seen = set()
    for shot in settings["shots"]:
        name = shot["name"]
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,80}", name) or name.lower() in seen:
            raise ValueError(f"Expected unique, portable shot name, got {name!r}")
        seen.add(name.lower())
        if settings.get("gallery"):
            for label in ("title", "caption"):
                if label in shot and not isinstance(shot[label], str):
                    raise ValueError(f"Expected a text {label} for {name}")
        scene = source(shot["scene"])
        opts = {**settings.get("defaults", {}), **shot.get("options", {})}
        if any(not re.fullmatch(r"[a-z][a-z0-9-]*", k) for k in opts) or {"pause-file", "resume-from"} & opts.keys():
            raise ValueError(f"Invalid or runner-owned option in {name}")
        if any(type(v) not in (str, int, float) or str(v).startswith("--") for v in opts.values()):
            raise ValueError(f"Use strings or numbers for photo arguments in {name}")
        if not str(opts.get("samples", "")).isdigit() or not 1 <= int(opts["samples"]) <= 100_000_000:
            raise ValueError(f"Specify a positive sample budget for {name}")
        if "size" in opts and not re.fullmatch(r"[1-9][0-9]*[xX][1-9][0-9]*", str(opts["size"])):
            raise ValueError(f"Expected WxH dimensions for {name}")
        if str(opts.get("integrator", "")).lower() in ("sppm", "mlt"):
            raise ValueError(f"{name} requires a resumable integrator")
        if opts.get("pack", "none") != "none":
            opts["pack"] = str(source(opts["pack"]))
        for key in ("weather-track", "track"):
            if key in opts:
                opts[key] = str(source(opts[key]))
        jobs[name] = (scene, opts)
    if not jobs:
        raise ValueError("An empty plan cannot produce stills")
    return settings, jar, jobs, digest.hexdigest()


def take_bytes(scene: Path, opts: dict) -> int:
    """Allowance for one new photo, including overlap with an atomic checkpoint."""
    if "size" in opts:
        width, height = map(int, opts["size"].lower().split("x"))
    else:
        # SceneSnapshot versions 1-6 share the origin, exposure and size header.
        with gzip.open(scene, "rb") as src:
            head = src.read(36)
        if len(head) != 36 or not head.startswith(b"NSGS"):
            raise ValueError(f"Missing scene dimensions in {scene}")
        width, height = struct.unpack_from(">ii", head, 28)
    pixels = width * height
    if min(width, height) < 1 or max(width, height) > 32768 or pixels > (2**31-1) // 16:
        raise ValueError(f"Invalid film size {width}x{height}")
    mode = opts.get("output", "full")
    if mode not in ("full", "exr", "png"):
        raise ValueError(f"Unknown output mode {mode}")
    # Five float4 arrays, plus gzip framing and incompressible blocks.
    # Two copies coexist only while publishing the new checkpoint.
    film = 81 * pixels
    if opts.get("color-exr", "off") not in ("on", "off") or (
            mode == "png" and opts.get("color-exr") == "on"):
        raise ValueError("color-exr must be on or off and needs full or exr output when enabled")
    # Six RGB layers (beauty, guides, depth, denoised and composite),
    # RGBA precipitation, scalar water path and an optional RGB export.
    color = int(opts.get("color-exr", "on") == "on")
    exr = 0 if mode == "png" else (92 + 12 * color) * pixels + (8 + color) * 16 * height
    # Both clean and pack output, with scanline filters and container overhead.
    png = 0 if mode == "exr" else 10 * pixels + 2 * height
    return max(2 * film, film + exr + png) + (16 << 20)


def read_report(folder: Path, opts: dict) -> dict | None:
    report = folder / "render.txt"
    if not report.is_file():
        return None
    info = dict(s.split("=", 1) for s in report.read_text(encoding="utf-8").splitlines() if "=" in s)
    mode = opts.get("output", "full")
    required = []
    if mode != "exr":
        required.append("final.png")
        if "png_shader_key" in info:
            required.append("final-post.png")
    if mode != "png":
        required.extend(["beauty.exr", "albedo.exr", "normal.exr"])
        if info.get("denoiser", "NONE") != "NONE":
            required.append("denoised.exr")
        if "precipitation" in info:
            required.extend(["weather.exr", "composite.exr"])
        # Legacy receipts predate the RGB export. An explicit request or
        # a declaration on a new receipt must be backed by a complete file.
        if opts.get("color-exr") == "on" or "color" in info:
            if info.get("color") != "color.exr":
                return None
            required.append("color.exr")
    # Recent reports list exact sizes, including optional depth and star guides.
    # Restrict receipt keys to local file names. Older reports only list roles.
    sizes = {k[6:]: v for k, v in info.items() if k.startswith("bytes.")}
    if sizes:
        if any(f not in sizes for f in required):
            return None
        for f, size in sizes.items():
            layer = f == "checkpoint.bin" or re.fullmatch(r"[a-zA-Z0-9_-]+[.](png|exr|sgstars)", f)
            if not layer or not size.isdigit() or int(size) <= 0:
                return None
            if not (folder / f).is_file() or (folder / f).stat().st_size != int(size):
                return None
    elif any(not (folder / f).is_file() or (folder / f).stat().st_size == 0 for f in required):
        return None
    if "size" in opts and info.get("resolution") != opts["size"].lower():
        return None
    # BOTH stops on GPU passes. Auxiliary CPU passes cannot complete a truncated GPU take.
    primary = "cpu" if str(opts.get("device", "gpu")).lower() == "cpu" else "gpu"
    counts = [int(info.get(k, "0")) for k in (f"{primary}_samples_per_pixel", f"{primary}_iterations", "samples_per_pixel")]
    # A legacy receipt has no byte count. Still reject an empty film.
    film = folder / "checkpoint.bin"
    if opts.get("keep-film") == "on" and (not film.is_file() or not film.stat().st_size):
        return None
    if max(counts) < int(opts["samples"]):
        return None
    return info


def log_tail(path: Path) -> str:
    if not path.is_file():
        return ""
    with path.open("rb") as f:
        f.seek(max(0, path.stat().st_size - 32768))
        return f.read().decode("utf-8", errors="replace")


def render_dir(root: Path, take: str) -> Path:
    return root / "spectralgi" / "renders" / take


def paused_at(root: Path, take: str, text: str) -> int | None:
    match = re.search(re.escape(PAUSED + take) + r" samples=(\d+)", text)
    if match is None:
        return None
    count = int(match.group(1))
    return count if count == 0 or (render_dir(root, take) / "checkpoint.bin").is_file() else None


def recover(root: Path, job: dict):
    """Report a JVM that finished after the runner was interrupted."""
    if job["state"] not in ("running", "interrupted") or not job["takes"]:
        return
    take = job["takes"][-1]
    text = log_tail(root / "logs" / (take + ".log"))
    count = paused_at(root, take, text)
    if count is not None:
        job.update(state="paused", paused=count)
    elif "expected" in job and read_report(render_dir(root, take), job["expected"]):
        job["state"] = "done"
    else:
        job["state"] = "interrupted"


def remaining_time(progress, target: int) -> str:
    """Estimate tracing time from this take only. Denoising and publishing are separate."""
    points = []
    for count, detail in progress[-6:]:
        timestamp = re.match(r"(\d+(?:\.\d+)?) s\b", detail)
        if timestamp:
            points.append((int(count), float(timestamp[1])))
    if len(points) < 2:
        return ""
    first, start = points[0]
    last, end = points[-1]
    if last <= first or last >= target or end - start < 10:
        return ""
    seconds = round((target - last) * (end - start) / (last - first))
    hours, tail = divmod(seconds, 3600)
    minutes, seconds = divmod(tail, 60)
    duration = f"{hours}h {minutes:02}m" if hours else f"{minutes}m {seconds:02}s"
    return f"  ~{duration} of tracing left"


def show(root: Path, state: dict):
    print(f"{root}  {'[pause requested]' if (root / PAUSE).exists() else ''}")
    for name, job in state["jobs"].items():
        label, count, detail = job["state"], 0, ""
        if job["takes"]:
            take = job["takes"][-1]
            folder = render_dir(root, take)
            text = log_tail(root / "logs" / (take + ".log"))
            progress = PROGRESS.findall(text)
            if progress:
                count, detail = progress[-1]
                detail = detail.strip()
            if label == "running" and not (root / PAUSE).exists():
                detail += remaining_time(progress, job["samples"])
            if label == "done":
                if read_report(folder, job.get("expected", {"samples": job["samples"]})):
                    count, detail = job["samples"], str(folder)
                else:
                    label, count, detail = "incomplete", "?", str(folder)
            elif label == "paused":
                count, detail = job.get("paused", 0), str(folder / "checkpoint.bin") if job.get("paused") else ""
            elif label == "failed":
                detail = str(root / "logs" / (take + ".log"))
        print(f"{name}  {label}  {count}/{job['samples']}  {detail}")


def run(plan: Path, root: Path, resume: bool):
    settings, jar, jobs, signature = inputs(plan)
    signal = root / PAUSE
    report = root / REPORT
    if report.is_file():
        state = json.loads(report.read_text(encoding="utf-8"))
        if state["signature"] != signature:
            raise ValueError("Plan, scene, track, pack or renderer changed. Give the new plan a fresh file name.")
    else:
        if any(p.name not in (PAUSE, "runner.lock", "renderer.lock", REPORT + ".new") for p in root.iterdir()):
            raise ValueError(f"Choose an empty output directory. No queue state in {root}")
        state = {"version": 1, "signature": signature, "jobs": {
            n: {"state": "pending", "samples": int(o["samples"]), "takes": []} for n, (_, o) in jobs.items()
        }}
        if settings.get("gallery"):
            state["gallery"] = settings["gallery"]
            state["labels"] = {shot["name"]: {k: shot[k] for k in ("title", "caption") if k in shot}
                               for shot in settings["shots"]}
        save(root, state)
    if resume and signal.exists():
        signal.unlink()
    (root / "logs").mkdir(exist_ok=True)
    limit = float(settings.get("reserveGiB", 2))
    if not 0 <= limit < float("inf"):
        raise ValueError("Invalid free-space reserve")
    java = settings.get("java", "java")
    if java != "java":
        java = str((plan.parent / java).resolve(strict=True))
    for name, (scene, opts) in jobs.items():
        record = state["jobs"][name]
        takes = record["takes"]
        if takes and read_report(render_dir(root, takes[-1]), opts):
            record["state"] = "done"
            save(root, state)
            continue
        if record["state"] == "done":
            raise RuntimeError(f"Published files for {name} are missing or incomplete")
        if signal.exists():
            break
        required = take_bytes(scene, opts) / 2**30
        free = shutil.disk_usage(root).free / 2**30
        if free < limit + required:
            raise RuntimeError(f"Only {free:.2f} GiB free. Allow {required:.2f} GiB for {name} "
                               f"on top of the {limit:g} GiB reserve.")
        take = f"{name}-{len(takes)+1:03d}"
        checkpoint = next((p for t in reversed(takes) if (p := render_dir(root, t) / "checkpoint.bin").is_file()), None)
        cmd = [java, "-Xmx6g", "-XX:MaxDirectMemorySize=6g", "-Djava.awt.headless=true", "-Dspectralgi.serialStills=true",
               "--enable-native-access=ALL-UNNAMED", "-cp", str(jar), "dev.spectralgi.Headless",
               "photo", str(scene), take, "--pause-file", str(signal)]
        if state.get("gallery") and opts.get("output") != "exr":
            cmd.insert(1, "-Dspectralgi.stillPreview=true")
        for key, value in opts.items():
            cmd.extend(["--" + key, str(value)])
        if checkpoint:
            cmd.extend(["--resume-from", str(checkpoint)])
        log = root / "logs" / (take + ".log")
        print(time.strftime("%Y-%m-%d %H:%M:%S"), take, checkpoint or "start at zero", flush=True)
        with log.open("xb") as out:
            takes.append(take)
            record["expected"] = {k: opts[k] for k in ("samples", "size", "output", "device", "keep-film") if k in opts}
            record["state"] = "running"
            save(root, state)
            try:
                status = subprocess.run(cmd, cwd=root, stdin=subprocess.DEVNULL, stdout=out,
                                        stderr=subprocess.STDOUT, check=False,
                                        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)).returncode
            except BaseException:
                record["state"] = "interrupted"
                save(root, state)
                raise
        text = log_tail(log)
        paused = paused_at(root, take, text)
        if status == 0 and paused is not None:
            record.update(state="paused", paused=paused)
            save(root, state)
            break
        if status or not read_report(render_dir(root, take), opts):
            record["state"] = "failed"
            save(root, state)
            raise RuntimeError(f"Incomplete render {take}, Java exit {status}. See {log}")
        record.update(state="done")
        save(root, state)
    show(root, state)


def launch(plan: Path, action: str):
    """Own all three streams so a waiting shell can close its pipes."""
    directory = plan.parent / "logs"
    directory.mkdir(exist_ok=True)
    log = directory / f"{plan.stem}-{action}-{time.time_ns()}.log"
    cmd = [sys.executable, "-B", "-u", str(Path(__file__).resolve()), str(plan), action]
    options = ({"creationflags": subprocess.CREATE_NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP}
               if os.name == "nt" else {"start_new_session": True})
    with log.open("xb") as stream:
        runner = subprocess.Popen(cmd, cwd=plan.parent, stdin=subprocess.DEVNULL, stdout=stream,
                                  stderr=subprocess.STDOUT, close_fds=True, **options)
    print(f"Runner PID {runner.pid}   {log}")
    # Surface a bad plan or a busy lock without waiting for the photo.
    try:
        code = runner.wait(timeout=1)
    except subprocess.TimeoutExpired:
        print("Use status for progress and pause before shutting down.")
        return
    if code:
        raise RuntimeError(f"Runner exit {code}. See {log}")
    print("Runner finished.")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("plan", type=Path)
    p.add_argument("action", choices=["check", "run", "pause", "resume", "status"])
    p.add_argument("--background", action="store_true", help="launch run or resume with independent output streams")
    args = p.parse_args()
    plan = args.plan.resolve(strict=True)
    if args.background:
        if args.action not in ("run", "resume"):
            p.error("--background is only valid with run or resume")
        return launch(plan, args.action)
    root = plan.parent / (plan.stem + "-output")
    if args.action == "check":
        _, jar, jobs, _ = inputs(plan)
        print(jar)
        for name, (scene, opts) in jobs.items():
            print(name, scene, opts, f"allow {take_bytes(scene, opts)/2**30:.2f} GiB")
    elif args.action == "status":
        if not (root / REPORT).exists():
            print(f"{root}  not started" + ("  [pause requested]" if (root / PAUSE).exists() else ""))
            return
        state = json.loads((root / REPORT).read_text(encoding="utf-8"))
        try:
            with exclusive(root), exclusive(root, "renderer.lock"):
                for job in state["jobs"].values():
                    recover(root, job)
        except RuntimeError:
            pass
        show(root, state)
    elif args.action == "pause":
        root.mkdir(exist_ok=True)
        (root / PAUSE).touch()
        print("Pause requested. Wait for the current full pass, checkpoint and partial image.")
    else:
        root.mkdir(exist_ok=True)
        with exclusive(root):
            # A surviving JVM still owns the output. Respect its pause
            # request and let it publish before starting another process.
            with exclusive(root, "renderer.lock"):
                pass
            run(plan, root, args.action == "resume")


if __name__ == "__main__":
    try:
        main()
    except (EOFError, KeyError, OSError, RuntimeError, TypeError, ValueError) as e:
        sys.exit(f"stills: {e}")
