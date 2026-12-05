"""Install the official Windows x64 1.21.1 client and Fabric in an isolated tree."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys
import time
import urllib.request
import zipfile


VERSION_SHA = 'ff7ef54488da4a711f3c8a781a9f79105bbe801a'
VERSION_URL = f'https://piston-meta.mojang.com/v1/packages/{VERSION_SHA}/1.21.1.json'
FABRIC_URL = 'https://meta.fabricmc.net/v2/versions/loader/1.21.1/0.20.1/profile/json'
JAVA_URL = 'https://cdn.azul.com/zulu/bin/zulu21.54.201-ca-jre21.0.13.1-win_x64.zip'
JAVA_SHA = '888995f738298e22c34c3e4bf72230573360e4b63a19455ec76c0bf59235a972'


def digest(file, algorithm='sha1'):
    with file.open('rb') as stream:
        return hashlib.file_digest(stream, algorithm).hexdigest()


def get_file(dest, url, sha=None, cache=(), algorithm='sha1'):
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and (not sha or digest(dest, algorithm) == sha):
        return dest
    part = dest.with_name(dest.name + '.download')
    for candidate in cache:
        if candidate.is_file() and sha and digest(candidate, algorithm) == sha:
            part.unlink(missing_ok=True)
            try:
                os.link(candidate, part)
            except OSError:
                shutil.copyfile(candidate, part)
            part.replace(dest)
            return dest
    for attempt in range(3):
        try:
            req = urllib.request.Request(url, headers={'User-Agent': 'SpectralGI-Instance/1.0'})
            with urllib.request.urlopen(req, timeout=35) as src, part.open('wb') as dst:
                shutil.copyfileobj(src, dst, length=1 << 20)
            if sha and digest(part, algorithm) != sha:
                raise ValueError('digest mismatch for ' + url)
            part.replace(dest)
            return dest
        except (ValueError, OSError) as error:
            part.unlink(missing_ok=True)
            if attempt == 2:
                raise RuntimeError(f'Could not install {dest.name} from {url}') from error
            time.sleep(attempt + 1)


def get_json(path, url, sha=None, cache=()):
    return json.loads(get_file(path, url, sha, cache).read_bytes())


def maven_path(name):
    group, artifact, version = name.split(':')
    return f'{group.replace(".", "/")}/{artifact}/{version}/{artifact}-{version}.jar'


def windows_enabled(library):
    rules = library.get('rules', [])
    allowed = not rules
    for rule in rules:
        if rule.get('os', {}).get('name', 'windows') == 'windows':
            allowed = rule['action'] == 'allow'
    return allowed and not library['name'].endswith(('natives-windows-arm64', 'natives-windows-x86'))


def prepare(root, cache, scratch):
    runtime = root / 'runtime'
    versions = runtime / 'versions/1.21.1'
    vanilla = get_json(versions / 'vanilla.json', VERSION_URL, VERSION_SHA)
    loader = get_json(versions / 'fabric.json', FABRIC_URL)
    assets = runtime / 'assets'
    client = vanilla['downloads']['client']
    sha = client['sha1']
    get_file(versions / 'client.jar', client['url'], sha, [cache / 'cache/SHA-1' / sha[:2] / sha])
    idx = vanilla['assetIndex']
    index_file = Path('indexes') / (idx['id'] + '.json')
    index = get_json(assets / index_file, idx['url'], idx['sha1'], [cache / 'assets' / index_file])

    def install_asset(sha):
        rel = Path('objects') / sha[:2] / sha
        get_file(assets / rel, f'https://resources.download.minecraft.net/{sha[:2]}/{sha}', sha,
                 [cache / 'assets' / rel, cache / 'cache/SHA-1' / sha[:2] / sha])

    asset_ids = {entry['hash'] for entry in index['objects'].values()}
    with ThreadPoolExecutor(max_workers=12) as pool:
        for _ in pool.map(install_asset, sorted(asset_ids)):
            pass
    print(f'Verified {len(asset_ids)} content-addressed assets.', flush=True)

    libs = []
    for lib in loader['libraries']:
        rel = maven_path(lib['name'])
        url = lib['url'] + rel
        sha = lib.get('sha1')
        if not sha:
            sha_file = get_file(scratch / (Path(rel).name + '.sha1'), url + '.sha1')
            sha = sha_file.read_text().strip().split()[0]
        libs.append((rel, url, sha))
    for lib in vanilla['libraries']:
        if windows_enabled(lib):
            artifact = lib['downloads']['artifact']
            libs.append((artifact['path'], artifact['url'], artifact['sha1']))

    def install_library(lib):
        rel, url, sha = lib
        get_file(runtime / 'libraries' / rel, url, sha,
                 [cache / 'libraries' / rel, cache / 'cache/SHA-1' / sha[:2] / sha])

    with ThreadPoolExecutor(max_workers=8) as pool:
        for _ in pool.map(install_library, libs):
            pass

    natives = runtime / 'natives'
    natives.mkdir(parents=True, exist_ok=True)
    for rel, _, _ in libs:
        if 'natives-windows.jar' in rel:
            with zipfile.ZipFile(runtime / 'libraries' / rel) as jar:
                for name in jar.namelist():
                    if name.lower().endswith('.dll'):
                        (natives / Path(name).name).write_bytes(jar.read(name))

    paths = ['runtime/libraries/' + rel for rel, _, _ in libs]
    paths.append('runtime/versions/1.21.1/client.jar')
    (runtime / 'classpath.txt').write_text('\n'.join(dict.fromkeys(paths)) + '\n', encoding='utf-8')
    print(f'Verified {len(libs)} JARs and installed x64 natives.', flush=True)

    if not (runtime / 'java21/bin/java.exe').exists():
        archive = get_file(scratch / 'zulu21-jre.zip', JAVA_URL, JAVA_SHA, algorithm='sha256')
        with zipfile.ZipFile(archive) as java:
            for info in java.infolist():
                relative = Path(*Path(info.filename).parts[1:])
                if info.is_dir() or not relative.parts:
                    continue
                output = runtime / 'java21' / relative
                output.parent.mkdir(parents=True, exist_ok=True)
                with java.open(info) as src, output.open('wb') as dst:
                    shutil.copyfileobj(src, dst)
    print('Runtime ready.', flush=True)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    import sgienv
    cli.add_argument('instance', type=Path, nargs='?', default=sgienv.instance(),
                     help='instance folder (default: instance in local.properties)')
    cli.add_argument('--cache', type=Path, default=Path(os.environ['APPDATA']) / '.minecraft',
                     help='an existing launcher directory whose verified files are reused instead of downloaded')
    cli.add_argument('--scratch', type=Path, default=sgienv.deps() / 'instance-downloads')
    args = cli.parse_args()
    prepare(args.instance.resolve(), args.cache.resolve(), args.scratch.resolve())
