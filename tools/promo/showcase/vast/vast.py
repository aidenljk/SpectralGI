"""Tiny vast.ai client for the rented render hosts: offers [gpus] | rent <ask> [disk] | wait <id> | info <id> |
destroy <id> | credit.  The API key comes from VAST_API_KEY (or the file named by VAST_API_KEY_FILE); `rent` attaches the
public key VAST_SSH_PUB (default ~/.ssh/id_ed25519.pub). Never print the key.
"""
import json, os, sys, time, urllib.request, urllib.parse, pathlib

KEY = (os.environ.get("VAST_API_KEY") or pathlib.Path(os.environ["VAST_API_KEY_FILE"]).read_text()).strip()
API = "https://console.vast.ai/api/v0"
PUB_FILE = os.environ.get("VAST_SSH_PUB", str(pathlib.Path.home().joinpath(".ssh", "id_ed25519.pub")))


def call(method, path, body=None, query=None):
    url = API + path + ("?" + urllib.parse.urlencode(query) if query else "")
    req = urllib.request.Request(url, method=method, headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"},
                                 data=json.dumps(body).encode() if body is not None else None)
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read() or b"{}")


def offers(names=("RTX 4070S", "RTX 4070S Ti"), gpus=None, exclude_cn=True):
    q = {"rentable": {"eq": True}, "rented": {"eq": False}, "verified": {"eq": True}, "gpu_name": {"in": list(names)},
         "reliability2": {"gte": 0.985}, "inet_down": {"gte": 300}, "type": "on-demand", "order": [["dph_total", "asc"]], "limit": 60}
    if gpus: q["num_gpus"] = {"eq": gpus}
    o = call("GET", "/bundles/", query={"q": json.dumps(q)})["offers"]
    if exclude_cn: o = [x for x in o if not str(x.get("geolocation", "")).endswith("CN")]
    return o


def show(o):
    for x in o:
        print(x["id"], x["gpu_name"], x["num_gpus"], round(x["dph_total"], 3), "rel", round(x.get("reliability2", 0), 3),
              "net", int(x.get("inet_down", 0)), int(x.get("inet_up", 0)), x.get("geolocation"), "cpu", int(x.get("cpu_cores_effective", 0)),
              "ram", int(x.get("cpu_ram", 0) / 1024), "disk", int(x.get("disk_space", 0)), "drv", x.get("driver_version"))


def rent(ask, disk=50, label="sgi"):
    r = call("PUT", f"/asks/{ask}/", {"client_id": "me", "image": "nvidia/cuda:12.4.1-devel-ubuntu22.04", "disk": disk,
                                      "runtype": "ssh_direct ssh_proxy", "env": {"NVIDIA_DRIVER_CAPABILITIES": "all"}, "label": label})
    iid = r["new_contract"]
    call("POST", f"/instances/{iid}/ssh/", {"ssh_key": pathlib.Path(PUB_FILE).read_text().strip()})
    return iid


def info(iid):
    d = call("GET", f"/instances/{iid}/")["instances"] or {}
    port = ((d.get("ports") or {}).get("22/tcp") or [{}])[0].get("HostPort")
    return d.get("actual_status"), d.get("public_ipaddr"), port


def wait(iid, timeout=420):
    t0 = time.time()
    while time.time() - t0 < timeout:
        s = info(iid)
        if s[0] == "running" and s[2]: return s
        time.sleep(8)
    return info(iid)


if __name__ == "__main__":
    c = sys.argv[1]
    if c == "offers": show(offers(gpus=int(sys.argv[2]) if len(sys.argv) > 2 else None))
    elif c == "rent": iid = rent(sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else 50); print(iid, *wait(iid))
    elif c == "wait": print(*wait(sys.argv[2]))
    elif c == "info": print(*info(sys.argv[2]))
    elif c == "destroy": print(call("DELETE", f"/instances/{sys.argv[2]}/"))
    elif c == "credit": print(call("GET", "/users/current/")["credit"])
