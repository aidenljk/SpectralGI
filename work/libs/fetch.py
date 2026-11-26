import json, urllib.request, zipfile, pathlib, sys, time
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
root = pathlib.Path(r"C:\Users\ROG\Documents\Codex\2026-11-21\rtx\work\libs")
for repo, key in (("RenderKit/oidn", "x64.windows.zip"), ("RenderKit/embree", "x64.windows.zip")):
    req = urllib.request.Request(f"https://api.github.com/repos/{repo}/releases/latest", headers={"User-Agent": "spectralgi"})
    rel = json.load(opener.open(req, timeout=60))
    assets = [a for a in rel["assets"] if a["name"].endswith(key)]
    print(repo, rel["tag_name"], rel["published_at"], [a["name"] for a in assets], flush=True)
    if not assets: continue
    a = assets[0]
    target = root / a["name"]
    if not target.exists() or target.stat().st_size != a["size"]:
        with opener.open(urllib.request.Request(a["browser_download_url"], headers={"User-Agent": "spectralgi"}), timeout=600) as r, open(target, "wb") as f:
            while True:
                chunk = r.read(1 << 20)
                if not chunk: break
                f.write(chunk)
    print("downloaded", target, target.stat().st_size, flush=True)
    with zipfile.ZipFile(target) as z: z.extractall(root)
    print("extracted", flush=True)
