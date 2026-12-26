"""Downloads the graded-ready EXR frames of the rented render hosts as they appear.

Each host writes half-float OpenEXR frames (RrDenoise -Dexr): live ones per render part to /opt/sgi/exr-live/<shot>/
(rrlive.sh) and the final pass to /opt/sgi/exr/<shot>/ (encode-shot.sh or rrfinal.sh, complete when FINAL exists; for a
shot split over hosts it covers only that host's parts, the others' live frames are final). A frame
is taken from a host whose shot is FINAL when there is one, otherwise from the newest live copy; a final frame that is
byte-identical to the live copy already downloaded is not fetched again (md5 checked on the host).

python fetch-exr.py <hosts file> <destination> [poll seconds]
hosts file: lines "name ip port ..."; destination gets <shot>/frame-NNNNN.exr and .fetch-state.json.
Stops when every shot in EXPECTED has all its frames, its FINAL exists and nothing is left to fetch.
"""
import hashlib, json, os, shutil, subprocess, sys, tarfile, threading, time
from concurrent.futures import ThreadPoolExecutor

EXPECTED = {"cathedral-nave": 193, "sakura-stream": 241, "harbor-glide": 193, "harbor-village": 193, "grotto-push": 241}
SSH = shutil.which("ssh") or "ssh"
# keepalives: a link that goes quiet mid-transfer otherwise hangs the read forever (it did, for 13 hours)
OPTS = ["-o", "ConnectTimeout=20", "-o", "BatchMode=yes", "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=4"]
# a single stream from Korea ran at ~0.4 Mbit/s, four at once at ~1.2: the per-connection rate is the limit there
STREAMS, BATCH, RETRIES = 4, 6, 20               # tar streams per host, frames per tar, retries per stream
FINALS = "_finals"                               # state key of the shots seen FINAL
LOCK = threading.Lock()                          # state updates / saves (hosts are fetched in parallel)


def ssh(host, cmd, **kw):
    name, ip, port = host
    return subprocess.run([SSH, "-n", *OPTS, "-p", port, "root@" + ip, cmd],
                          capture_output=True, timeout=600, **kw)


def listing(host):
    cmd = ("cd /opt/sgi; for d in exr exr-live; do [ -d $d ] && find $d -name 'frame-*.exr' -printf '%p %s %T@\\n'; done; "
           "for f in exr/*/FINAL; do [ -f $f ] && echo FINAL $f; done; true")
    r = ssh(host, cmd)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.decode(errors="replace").strip()[-200:])
    files, final = [], set()
    for line in r.stdout.decode().splitlines():
        p = line.split()
        if len(p) == 2 and p[0] == "FINAL":
            final.add(p[1].split("/")[1])
        elif len(p) == 3 and p[0].endswith(".exr"):
            kind, shot, fn = p[0].split("/")
            files.append((kind, shot, int(fn[6:11]), p[0], int(p[1]), float(p[2])))
    return files, final


def remote_md5(host, paths):
    out = {}
    for i in range(0, len(paths), 200):
        r = ssh(host, "cd /opt/sgi && md5sum " + " ".join(paths[i:i + 200]))
        for line in r.stdout.decode().splitlines():
            h, p = line.split(None, 1)
            out[p.strip()] = h
    return out


def fetch(host, items, dest, state):
    """items: list of (key, remote path, info); streams one tar per batch."""
    name, ip, port = host
    for i in range(0, len(items), BATCH):
        batch = items[i:i + BATCH]
        by_path = {it[1]: it for it in batch}
        proc = subprocess.Popen([SSH, *OPTS, "-p", port, "root@" + ip,
                                 "cd /opt/sgi && tar cf - " + " ".join(by_path)], stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        stream = Watched(proc)
        try:
            with tarfile.open(fileobj=stream, mode="r|") as tar:
                for m in tar:
                    it = by_path.get(m.name)
                    if it is None or not m.isfile():
                        continue
                    key, path, info = it
                    shot, frame = key.split("/")
                    d = os.path.join(dest, shot); os.makedirs(d, exist_ok=True)
                    target = os.path.join(d, "frame-%05d.exr" % int(frame)); tmp = target + ".part"
                    md5 = hashlib.md5(); src = tar.extractfile(m)
                    with open(tmp, "wb") as f:
                        while chunk := src.read(1 << 20):
                            md5.update(chunk); f.write(chunk)
                    if os.path.getsize(tmp) != info["size"]:
                        os.remove(tmp); continue
                    os.replace(tmp, target)
                    with LOCK:
                        info["md5"] = md5.hexdigest(); state[key] = info
        except Exception:
            if not stream.stalled:
                raise
        finally:
            stream.close()
        if stream.stalled:
            raise RuntimeError("no data for %d s, stream killed" % STALL)
        with LOCK:
            save(dest, state)


STALL = 120                                      # seconds without a byte before a tar stream is killed


class Watched:
    """proc.stdout for tarfile, killing proc when no data arrives for STALL seconds: the keepalives only catch a dead
    link, and a live one whose transfer stalls hung a stream for 3.5 hours."""

    def __init__(self, proc):
        self.proc, self.last, self.stalled, self.done = proc, time.time(), False, threading.Event()
        threading.Thread(target=self.watch, daemon=True).start()

    def watch(self):
        while not self.done.wait(10):
            if time.time() - self.last > STALL:
                self.stalled = True; self.proc.kill(); return

    def read(self, n=-1):
        b = self.proc.stdout.read(n)
        self.last = time.time()
        return b

    def close(self):
        # ssh sometimes stays up after the tar ended (all frames written, then 50 min waiting on it)
        self.done.set()
        try:
            self.proc.wait(timeout=30)
        except subprocess.TimeoutExpired:
            self.proc.kill(); self.proc.wait()


def save(dest, state):
    tmp = os.path.join(dest, ".fetch-state.json.tmp")
    with open(tmp, "w") as f:
        json.dump(state, f)
    os.replace(tmp, os.path.join(dest, ".fetch-state.json"))


def main():
    hosts = [tuple(l.split()[:3]) for l in open(sys.argv[1]) if l.strip()]
    dest = sys.argv[2]; poll = int(sys.argv[3]) if len(sys.argv) > 3 else 120
    os.makedirs(dest, exist_ok=True)
    sp = os.path.join(dest, ".fetch-state.json")
    state = json.load(open(sp)) if os.path.exists(sp) else {}
    while True:
        cands = {}                                     # key -> list of (priority, mtime, host, path, size)
        # shots whose final pass ran (on some host); kept in the state so a host destroyed after its frames were
        # fetched still counts
        finals = set(state.get(FINALS, []))
        for h in hosts:
            try:
                files, final = listing(h)
            except Exception as e:
                print(time.strftime("%H:%M:%S"), h[0], "unreachable:", e, flush=True); continue
            finals |= final
            for kind, shot, frame, path, size, mtime in files:
                if kind == "exr" and shot not in final:
                    continue                           # full-sequence pass still running
                pri = 1 if kind == "exr" else 0
                cands.setdefault("%s/%d" % (shot, frame), []).append((pri, mtime, h, path, size))
        state[FINALS] = sorted(finals)
        todo, md5_check = {}, {}
        for key, lst in cands.items():
            pri, mtime, h, path, size = max(lst, key=lambda c: (c[0], c[1]))
            info = {"kind": "final" if pri else "live", "host": h[0], "path": path, "size": size, "mtime": mtime}
            old = state.get(key)
            if old and all(old.get(k) == info[k] for k in ("kind", "host", "path", "size", "mtime")):
                continue
            if old and pri == 1 and old.get("kind") == "live" and old.get("size") == size:
                md5_check.setdefault(h, []).append((key, path, info))
            else:
                todo.setdefault(h, []).append((key, path, info))
        for h, items in md5_check.items():
            sums = remote_md5(h, [it[1] for it in items])
            for key, path, info in items:
                if sums.get(path) and sums[path] == state[key].get("md5"):
                    info["md5"] = sums[path]; state[key] = info
                else:
                    todo.setdefault(h, []).append((key, path, info))
        save(dest, state)
        def run(h, items):
            # a dropped stream (Korea drops them often) retries its remaining frames at once instead of idling
            # until the round ends
            for attempt in range(RETRIES + 1):
                left = [it for it in items if state.get(it[0]) is not it[2]]
                if not left:
                    return len(items)
                try:
                    fetch(h, left, dest, state); return len(items)
                except Exception as e:
                    print(time.strftime("%H:%M:%S"), h[0], "fetch failed:", e, flush=True)
                    time.sleep(10)
            return sum(1 for it in items if state.get(it[0]) is it[2])
        jobs = []                                      # STREAMS interleaved streams per host, frames in order
        for h, items in todo.items():
            items.sort(key=lambda it: (it[0].split("/")[0], int(it[0].split("/")[1])))
            jobs += [(h, items[k::STREAMS]) for k in range(min(STREAMS, len(items)))]
        pending = sum(len(v) for v in todo.values())
        with ThreadPoolExecutor(max(1, len(jobs))) as pool:
            got = sum(pool.map(lambda j: run(*j), jobs))
        summary = []
        # a split shot's final pass only covers the parts that rendered on its host (rrfinal.sh): done = every frame
        # here, the shot's FINAL exists, and this round fetched everything it found
        done = got == pending
        for shot, n in EXPECTED.items():
            have = [v for k, v in state.items() if k.startswith(shot + "/")]
            fin = sum(1 for v in have if v["kind"] == "final")
            summary.append("%s %d/%d (final %d)" % (shot, len(have), n, fin))
            done &= len(have) >= n and shot in finals
        print(time.strftime("%H:%M:%S"), "fetched", got, "|", ", ".join(summary), flush=True)
        if done:
            print("ALL FINAL", flush=True); return
        time.sleep(poll)


if __name__ == "__main__":
    main()
