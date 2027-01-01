"""Read-only estimate of the block textures and leaf variants in one 1.21.1 pack.

Run with Python 3.10+. Never extract ZIP entries, load image pixels, query
the game, or write to the archive. See README.md for limits of a single pack.
"""
from __future__ import annotations

import argparse
import json
import re
import struct
from collections import Counter
from pathlib import Path
from zipfile import BadZipFile, ZipFile, ZIP_DEFLATED, ZIP_STORED
from zlib import crc32, error as ZlibError

MIB = 1 << 20
PNG = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"
ASSET = re.compile(r"assets/([a-z0-9_.-]+)/(textures/block|models|blockstates)/([a-z0-9_./-]+)")
ATLAS = re.compile(r"Created: (\d+)x(\d+)(?:x\d+)? minecraft:textures/atlas/blocks\.png-atlas\b")
POOL = re.compile(r"Block detail: (\d+) sources, (\d+) tiles of (\d+) px, (\d+) MiB capacity\b")


def header(z, info):
    with z.open(info) as src:
        h = src.read(33)
    if len(h) != 33 or not h.startswith(PNG) or crc32(h[12:29]) != int.from_bytes(h[29:33], "big"):
        raise ValueError("Invalid PNG header")
    w, h = struct.unpack(">II", h[16:24])
    if not (0 < w < 1 << 31 and 0 < h < 1 << 31):
        raise ValueError("Invalid PNG dimensions")
    return w, h


def positive(value):
    if type(value) != int or value <= 0:
        raise ValueError("Expected a positive integer")
    return value


def timeline(dim, meta):
    """Return the atlas frame size and whether DetailSources must keep the timeline."""
    if "animation" not in meta:
        return dim, False
    a = meta["animation"]
    if not isinstance(a, dict):
        raise ValueError("Bad animation")
    w, h = dim
    if "width" not in a and "height" not in a:
        w = h = min(dim)
    w, h = positive(a.get("width", w)), positive(a.get("height", h))
    if dim[0] % w or dim[1] % h:
        raise ValueError("Partial frames")
    ticks = positive(a.get("frametime", 1))
    frames = a.get("frames", [])
    if not isinstance(frames, list):
        raise ValueError("Expected frames array")
    count = dim[0] // w * (dim[1] // h)
    for frame in frames:
        if isinstance(frame, dict):
            positive(frame.get("time", ticks))
            frame = frame.get("index")
        if type(frame) != int or not 0 <= frame < count:
            raise ValueError("Invalid frame index")
    return (w, h), count > 1 or len(frames) > 1


def identifier(ref):
    return ref if ":" in ref else "minecraft:" + ref


def strings(data, key=None):
    """All string values, or only values of a specific key."""
    if isinstance(data, list):
        for item in data:
            yield from strings(item, key)
    elif isinstance(data, dict):
        for k, v in data.items():
            if isinstance(v, str) and (key is None or k == key):
                yield v
            elif isinstance(v, (dict, list)):
                yield from strings(v, key)
    elif isinstance(data, str) and key is None:
        yield data


def leaf_shapes(entries, models):
    """Follow parent chains within the ZIP. Count distinct models, not rotations."""
    resolved = {}

    def local_shape(ref):
        seen = set()
        while ref not in resolved and ref in models and ref not in seen:
            seen.add(ref)
            elements, parent = models[ref]
            if elements is not None:
                resolved[ref] = elements
                break
            ref = parent
        answer = resolved.get(ref)
        for visited in seen:
            resolved[visited] = answer
        return answer

    result = {}
    for block, refs in sorted(entries.items()):
        declared, unknown = {}, []
        for ref in sorted(refs):
            shape = local_shape(ref)
            if shape is None:
                unknown.append(ref)
            else:
                declared[ref] = shape
        result[block] = dict(models=len(refs), resolved=len(declared),
                             max_elements=max(declared.values(), default=0), external_or_invalid=unknown)
    return result


def sources(z):
    if "pack.mcmeta" not in z.namelist():
        raise ValueError("Expected pack.mcmeta at the ZIP root")
    if len(z.infolist()) > 150000:
        raise ValueError("Too many entries for this inspector")
    png, meta, models, states = {}, {}, {}, {}
    linked, issues, seen = set(), [], set()
    inspect_models = True
    json_left = 96 * MIB

    def read(info):
        nonlocal json_left
        if info.file_size > min(json_left, 8 * MIB):
            raise ValueError("Exceeded JSON inspection limit")
        json_left -= info.file_size
        value = json.loads(z.read(info).decode("utf-8-sig"))
        if not isinstance(value, dict):
            raise ValueError("Expected an object")
        return value

    for info in z.infolist():
        name = info.filename
        if name in seen and not info.is_dir():
            raise ValueError("Duplicate entry in ZIP")
        seen.add(name)
        match = ASSET.fullmatch(name)
        if not match and name not in ("pack.mcmeta", "assets/minecraft/atlases/blocks.json"):
            continue
        if info.compress_type not in (ZIP_DEFLATED, ZIP_STORED):
            raise ValueError("Use a stored or DEFLATE archive")
        if not match:
            data = read(info)
            if name == "pack.mcmeta":
                if not isinstance(data.get("pack"), dict):
                    raise ValueError("Missing pack description")
                if "overlays" in data or "filter" in data:
                    issues.append("pack overlays and filters not resolved")
            else:
                issues.append("custom block atlas sources not resolved")
            continue
        ns, kind, tail = match.groups()
        if ".." in tail.split("/") or tail.startswith("/"):
            issues.append("invalid resource path")
            continue
        if kind == "textures/block":
            if tail.endswith(".png"):
                key = ns + ":block/" + tail[:-4]
                png[key] = header(z, info)
            elif tail.endswith(".png.mcmeta"):
                key = ns + ":block/" + tail[:-11]
                try:
                    meta[key] = read(info)
                except (ValueError, RecursionError):
                    meta[key] = {"animation": None}
        elif tail.endswith(".json"):
            key = ns + ":" + tail[:-5]
            try:
                data = read(info)
                if kind == "models":
                    linked.update(identifier(v) for v in strings(data) if v.endswith(("_s", "_n")))
                    shape = data.get("elements")
                    parent = data.get("parent")
                    models[key] = (len(shape) if isinstance(shape, list) else None,
                                   identifier(parent) if isinstance(parent, str) else None)
                elif re.search(r"(?:^|/|_)leaves$", tail[:-5]):
                    states[key] = {identifier(v) for v in strings(data, "model")}
            except (ValueError, RecursionError):
                if kind == "models":
                    inspect_models = False
                issues.append("unreadable " + kind + " entry " + key)
    # A pack may replace oak_leaves.json under models with only a parent
    # field. The ordinary vanilla blockstate still selects this model.
    overrides = {key: {key} for key in models if re.search(r":block/(?:.*/)?(?:[^/]*_)?leaves$", key)}
    return (png, meta, linked if inspect_models else None, leaf_shapes(states, models),
            leaf_shapes(overrides, models), issues)


def from_log(path):
    """Use only the most recent completed block stitch, never copy log contents."""
    atlas = observed = None
    with path.open(encoding="utf-8", errors="replace") as src:
        for line in iter(lambda: src.readline(65536), ""):
            if hit := ATLAS.search(line):
                atlas = tuple(map(int, hit.groups()))
                observed = None
            elif atlas and (hit := POOL.search(line)):
                observed = tuple(map(int, hit.groups()))
    if not atlas:
        raise ValueError("No block atlas dimensions in the log")
    return atlas, observed


def capacity(eligible, limit, atlas):
    """DetailLayout uses whole rows, even if the last row contains just one tile."""
    w, h = atlas
    if min(w, h) <= 0 or max(w, h) > 32768 or w*h > 1 << 28:
        raise ValueError("Atlas outside scene format limits")
    side, unit = max(eligible), min(eligible)
    row = 12 * w * side
    room = max(0, min(32768, (1 << 28) // w) - h - 512)
    across = w // side if w >= 1024 and (w | h) % 64 == 0 else 0
    total = sum(size*size*n for size, n in eligible.items())
    squares = (total + side*side - 1) // (side*side)
    rows = min(limit*MIB // row, room // side)
    used = min(squares, rows * across)
    return dict(atlas=[w, h], row_bytes=row, unit=unit, slots=used * (side // unit)**2,
                reserved_bytes=((used+across-1)//across if across else 0) * row)


def inspect(path, budget=-1, keep=False, atlas=None, log=None):
    if budget < -1 or budget > 1536 or (atlas and log):
        raise ValueError("Use one atlas source and a budget of -1 to 1536 MiB")
    with ZipFile(path) as z:
        png, meta, linked, shapes, overrides, issues = sources(z)
    if not png:
        issues.append("no conventional assets/*/textures/block/*.png entries")
    observed = None
    if log:
        atlas, observed = from_log(log)
    candidates = set()
    pairs = 0
    for key, dim in png.items():
        maps = (key+"_s", key+"_n")
        if all(m in png for m in maps):
            pairs += 1
            candidates.update(maps)
            if any(png[m] != dim for m in maps):
                issues.append("different map dimensions for " + key)
    hidden = candidates - linked if not keep and linked is not None else set()
    if linked is None and not keep:
        issues.append("retained companions after a model read error")
    sizes = Counter()
    ordinary, animated = [], []
    eligible = Counter()
    texels = frames = 0
    largest = 0
    for key in sorted(png.keys() - hidden):
        dims = png[key]
        w, h = dims
        texels += w*h
        largest = max(largest, w*h)
        sizes[f"{w}x{h}"] += 1
        try:
            (fw, fh), moving = timeline(dims, meta.get(key, {}))
        except ValueError:
            fw, fh, moving = w, h, None
            issues.append("check animation metadata for " + key)
        frames += fw*fh
        if moving is False and w == h and w in (256, 512, 1024):
            eligible[w] += 1
        elif moving:
            animated.append(key)
        elif max(w, h) > 128:
            ordinary.append(key)
    full = sum(s*s*n for s, n in eligible.items())
    count = sum(eligible.values())
    proxy = bool(full and budget != 0 and (budget > 0 or full >= 32*MIB))
    stitch = frames - (full - count*128*128 if proxy else 0)
    limit = 240 if budget == -1 else budget
    layout = capacity(eligible, limit, atlas) if proxy and atlas else None
    if layout and not layout["slots"]:
        issues.append("pool has no full row, eligible sprites stay at 128")
    if stitch > (1 << 28):
        issues.append("block frames alone exceed the scene texel limit")
    if proxy and not layout:
        issues.append("supply the matching game log to account for row width and height")
    if observed:
        predicted = ((count, layout["slots"], layout["unit"], layout["reserved_bytes"]//MIB)
                     if layout else None)
        if predicted != observed:
            issues.append("pool differs from log, check pack stack, atlas rules and launch options")
    elif log and layout and layout["slots"]:
        issues.append("matching pool message missing from the log")
    return dict(block_png=len(png), pairs=pairs, companions_removed=len(hidden),
                model_references=sorted(candidates & (linked or set())),
                sprite_sizes=dict(sorted(sizes.items())), eligible=dict(sorted(eligible.items())),
                animated=animated, other_large=ordinary, leaf_states=shapes, leaf_overrides=overrides,
                rgba_source_bytes=4*texels, largest_rgba_bytes=4*largest,
                frame_bytes=4*frames, stitch_bytes=4*stitch,
                eligible_triplet_bytes=12*full, budget_mib=budget, proxy=proxy,
                atlas=list(atlas) if atlas else None, pool=layout,
                observed_pool=(dict(sources=observed[0], slots=observed[1], unit=observed[2],
                                    reported_mib=observed[3]) if observed else None),
                warnings=issues)


def chinese_note(warning):
    notes = {
        "pack overlays and filters not resolved": "未合并资源包的覆盖目录和过滤规则",
        "custom block atlas sources not resolved": "未应用自定义方块图集规则",
        "no conventional assets/*/textures/block/*.png entries": "未找到标准方块贴图目录",
        "retained companions after a model read error": "模型读取出错，估算时保留全部配套贴图",
        "pool has no full row, eligible sprites stay at 128": "放不下一整行。可按需载入的贴图将保持在 128 像素",
        "block frames alone exceed the scene texel limit": "仅方块单帧图块就已超过场景像素上限",
        "supply the matching game log to account for row width and height":
            "提供同一配置的游戏日志或假定的图集尺寸，可估算附加区能放几格",
        "pool differs from log, check pack stack, atlas rules and launch options":
            "附加区与日志不符，请检查叠包、图集规则和启动参数",
        "matching pool message missing from the log": "日志中未找到对应的附加区记录",
    }
    return notes.get(warning, warning)


def describe(r, zh=False):
    def label(en, cn):
        return cn if zh else en

    def show(en, cn, value):
        print(label(en, cn), " ", value)

    def mib(key):
        return f"{r[key] / MIB:,.3f} MiB"

    def capacity_text(slots, side, mib):
        return f"{slots} " + label("slots of ", "格，每格 ") + f"{side} × {side} px   ({mib:,.3f} MiB)"

    show("Block PNG files", "方块 PNG 数量", r["block_png"])
    show("Companion maps outside the stitch", "移出颜色图集的配套贴图", r["companions_removed"])
    show("Eligible static sprites", "可按需载入的静态贴图",
         "   ".join(f"{s} px × {n}" for s, n in r["eligible"].items()) or "0")
    show("Using 128 px base", "使用 128 像素基础图", label("yes", "是") if r["proxy"] else label("no", "否"))
    show("Animation timelines or grids", "保留原尺寸的动画或分帧图", len(r["animated"]))
    show("Other large sprites", "其他大尺寸贴图", len(r["other_large"]))
    show("Largest decoded RGBA sprite", "最大单张图片解码为 RGBA", mib("largest_rgba_bytes"))
    show("Block RGBA frames, before and after", "方块颜色图单帧合计，原始与按当前设置",
         mib("frame_bytes") + "  →  " + mib("stitch_bytes"))
    show("Eligible full sets at 12 bytes/texel", "合格贴图全部保留三层的等效数据量",
         mib("eligible_triplet_bytes"))
    if pool := r["pool"]:
        w, h = pool['atlas']
        show("Block atlas", "方块图集", f"{w} × {h}")
        show("Minimum row", "一整行所需空间", f"{pool['row_bytes']/MIB:,.3f} MiB")
        show("Additional rows", "预计附加区容量",
             capacity_text(pool["slots"], pool["unit"], pool["reserved_bytes"] / MIB))
    if seen := r["observed_pool"]:
        show("Game log", "日志记录",
             capacity_text(seen["slots"], seen["unit"], seen["reported_mib"]))
    for category, en, cn in (("leaf_states", "Leaf blockstates", "树叶方块状态文件"),
                             ("leaf_overrides", "Named leaf models", "以树叶命名的方块模型")):
        show(en, cn, len(r[category]))
        for block, shape in list(r[category].items())[:12]:
            print("  ", block, f"{shape['resolved']}/{shape['models']}",
                  label("models resolved locally, max elements", "个模型在包内找到几何定义，最多包含的部件数"),
                  shape['max_elements'])
    print(label("Single-pack estimate. Excludes vanilla assets, padding, entities and GPU structures.",
                "只估算这一个包的图块。未计原版资源、排版留白、实体及光追结构。"))
    for warning in r["warnings"][:12]:
        print(" !", chinese_note(warning) if zh else warning)
    if len(r["warnings"]) > 12:
        print(" …", len(r["warnings"]) - 12, label("more, see --json", "项，详见 --json"))


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("pack", type=Path)
    ap.add_argument("--budget", type=int, default=-1, help="detailPoolMiB, -1 for auto, 0 for original stitch")
    ap.add_argument("--keep-companions", action="store_true")
    group = ap.add_mutually_exclusive_group()
    group.add_argument("--atlas", metavar=("WIDTH", "HEIGHT"), type=int, nargs=2, help="Assumed base atlas dimensions")
    group.add_argument("--log", type=Path, help="Read the latest block atlas and pool size from a matching client log")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--zh", action="store_true", help="Print a Chinese summary")
    args = ap.parse_args()
    try:
        report = inspect(args.pack, args.budget, args.keep_companions, args.atlas, args.log)
    except (OSError, ValueError, RuntimeError, RecursionError, BadZipFile, ZlibError, EOFError) as error:
        ap.error(str(error))
    if args.json:
        print(json.dumps(report, indent=2, sort_keys=True))
    else:
        describe(report, args.zh)


if __name__ == "__main__":
    main()
