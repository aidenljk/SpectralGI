"""Conservative, per-program build cache for NVRTC.

One replaceable slot per compiler target, independent of the number of edits.
The record binds the native include graph, SDK, flags, and a digest of the
compiled bytes. The packager always assembles the complete module set.
"""
from hashlib import sha256
from pathlib import Path
import json
import re
import tempfile

DIRECTIVE = re.compile(rb'(?m)^\s*#\s*include\b([^\n]*)')
LITERAL = re.compile(rb'\s*(?:"([^"]+)"|<([^>]+)>)')


def fingerprint(files):
    h = sha256()
    for path in sorted(files):
        h.update(str(path).encode("utf8") + b"\0")
        with path.open("rb") as data:
            entry = sha256()
            for block in iter(lambda: data.read(1 << 20), b""):
                entry.update(block)
            h.update(entry.digest())
    return h.digest()


def toolchain(sdk):
    paths = [sdk / "cuda/bin" / name for name in ("nvrtc-builtins64_129.dll", "nvrtc64_120_0.dll")]
    for package in ("cuda", "optix"):
        paths.extend(p for p in (sdk / package / "include").rglob("*") if p.is_file())
    return fingerprint(paths)


def inputs(root, source):
    """Scan all preprocessor branches, even if inactive for this translation unit.
    Unknown includes invalidate reuse. The separate toolchain digest covers SDK files.
    """
    todo, files = [root / source], set()
    while todo:
        path = todo.pop().resolve()
        if path in files:
            continue
        files.add(path)
        # Backslash-newline splicing happens before preprocessor directives.
        text = re.sub(rb'\\\r?\n', b'', path.read_bytes())
        if b'__has_include' in text or re.search(rb'(?m)^\s*#\s*include_next\b', text):
            return None
        for directive in DIRECTIVE.finditer(text):
            match = LITERAL.match(directive[1])
            if not match:
                return None
            name = (match[1] or match[2]).decode("utf8")
            search = (path.parent, root) if match[1] else (root,)
            child = next((folder / name for folder in search if (folder / name).is_file()), None)
            if child is not None:
                todo.append(child)
            elif match[1]:
                return None
    return fingerprint(files)


def key(source, options, deps, sdk):
    if deps is None:
        return None
    return sha256(b"SGD1" + sdk + deps + json.dumps([source, options]).encode()).digest()


def read(slot, signature):
    if signature is None:
        return None
    try:
        record = slot.read_bytes()
    except OSError:
        return None
    if len(record) <= 64 or record[:32] != signature:
        return None
    data = record[64:]
    return data if sha256(data).digest() == record[32:64] else None


def replace(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = tempfile.NamedTemporaryFile(dir=path.parent, delete=False)
    name = Path(tmp.name)
    try:
        with tmp:
            tmp.write(data)
        name.replace(path)
    finally:
        name.unlink(missing_ok=True)


def write(slot, signature, data):
    if signature is not None:
        replace(slot, signature + sha256(data).digest() + data)
