#!/usr/bin/env python3
"""Pinned, project-local dependency environments and a bounded content cache."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request
import uuid

LIMIT = 2 * 1024 * 1024 * 1024
ITEM_LIMIT = 512 * 1024 * 1024
DIGEST = re.compile(r"^[0-9a-f]{64}$")
REQUIREMENT = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*==[A-Za-z0-9][A-Za-z0-9.!+_-]* (?:--hash=sha256:[0-9a-f]{64})(?: --hash=sha256:[0-9a-f]{64})*$")
MARKER = 'phonehw-deps-v1\n'


def directory(path):
    """Create/check every component without following symlinks."""
    path = Path(os.path.abspath(path))
    current = Path(path.anchor)
    for part in path.parts[1:]:
        current = current / part
        try:
            current.mkdir()
        except FileExistsError:
            pass
        if current.is_symlink() or not current.is_dir():
            raise ValueError('unsafe directory: ' + str(current))
    return path


def managed(path):
    path = Path(path)
    # A pre-existing unmarked directory is never adopted.
    if path.exists() or path.is_symlink():
        directory(path)
        marker = path / '.phonehw-owner'
        if marker.is_symlink() or not marker.is_file() or marker.read_text(encoding='utf8') != MARKER:
            raise ValueError('unowned dependency directory: ' + str(path))
    else:
        directory(path.parent)
        path.mkdir(mode=0o700)
        (path / '.phonehw-owner').write_text(MARKER, encoding='utf8')
    return path


def cache():
    return managed(Path.home() / '.cache/phonehw/deps')


def project_file(name):
    root = Path.cwd().resolve()
    path = Path(os.path.abspath(name))
    try:
        rel = path.relative_to(root)
    except ValueError:
        raise ValueError('lock files must be inside the project')
    if not rel.parts:
        raise ValueError('lock file required')
    parent = root
    for part in rel.parts:
        parent = parent / part
        if parent.is_symlink():
            raise ValueError('symlink in lock file path')
    if not path.is_file() or path.stat().st_size > 4 * 1024 * 1024:
        raise ValueError('invalid lock file')
    return path.read_bytes()


def environment(kind):
    root = Path.cwd().resolve()
    base = managed(root / '.phonehw/dependency-envs')
    parent = directory(base / kind)
    target = parent / uuid.uuid4().hex
    target.mkdir(mode=0o700)
    return target


def clean_env():
    return {k: v for k, v in os.environ.items() if not (
        k.upper().startswith(('PIP_', 'NPM_CONFIG_')) or
        k.upper() in ('PYTHONPATH', 'PYTHONHOME', 'VIRTUAL_ENV', 'NODE_OPTIONS'))}


def install_python(args):
    content = project_file(args.lock)
    lines = content.decode('utf8').splitlines()
    if not lines or any(not REQUIREMENT.fullmatch(line) for line in lines):
        raise ValueError('each requirement must be name==version and SHA-256 hash(es), one per line')
    names = [re.split(r'==', line, 1)[0].lower().replace('_', '-').replace('.', '-') for line in lines]
    if len(set(names)) != len(names):
        raise ValueError('duplicate requirement')
    target = environment('python')
    lock = target / 'requirements.lock'
    lock.write_bytes(content)
    env = clean_env()
    env['PIP_CONFIG_FILE'] = os.devnull
    record = {'lockSha256': hashlib.sha256(content).hexdigest(), 'source': 'https://pypi.org/simple'}
    (target / 'source.json').write_text(json.dumps(record) + '\n', encoding='utf8')
    subprocess.run([sys.executable, '-I', '-m', 'venv', str(target / 'venv')], check=True, env=env)
    python = target / 'venv' / ('Scripts/python.exe' if os.name == 'nt' else 'bin/python')
    subprocess.run([str(python), '-I', '-m', 'pip', 'install', '--index-url', 'https://pypi.org/simple',
                    '--require-hashes', '--only-binary=:all:', '--no-deps', '-r', str(lock)], check=True, env=env)
    (target / 'complete').write_text('ok\n', encoding='utf8')
    print(json.dumps({'environment': str(target / 'venv'), **record}, ensure_ascii=False))


def install_npm(args):
    manifest_bytes = project_file(args.manifest)
    lock_bytes = project_file(args.lock)
    manifest, lock = json.loads(manifest_bytes), json.loads(lock_bytes)
    if not isinstance(manifest, dict) or not isinstance(lock, dict):
        raise ValueError('invalid npm manifest or lock')
    packages = lock.get('packages')
    if lock.get('lockfileVersion') not in (2, 3) or not isinstance(packages, dict) or '' not in packages:
        raise ValueError('npm lockfile v2/v3 with packages required')
    if any(name in manifest for name in ('workspaces', 'overrides', 'bundleDependencies', 'bundledDependencies')):
        raise ValueError('workspace, override and bundled dependencies are unsupported')
    if not isinstance(packages[''], dict):
        raise ValueError('invalid npm manifest')
    for section in ('dependencies', 'devDependencies', 'optionalDependencies'):
        specs = manifest.get(section, {})
        if not isinstance(specs, dict) or any(not isinstance(v, str) or not re.fullmatch(r'\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?', v) for v in specs.values()):
            raise ValueError('npm direct dependencies require exact versions')
    for name, item in packages.items():
        if not name:
            continue
        if not name.startswith('node_modules/') or '..' in name.split('/') or not isinstance(item, dict) or item.get('link'):
            raise ValueError('unsupported npm lock path')
        url = urllib.parse.urlsplit(item.get('resolved', ''))
        if url.scheme != 'https' or url.netloc != 'registry.npmjs.org' or url.query or url.fragment or not url.path:
            raise ValueError('npm packages must use the official HTTPS registry')
        if not re.fullmatch(r'sha(?:256|512)-[A-Za-z0-9+/]+={0,2}', item.get('integrity', '')):
            raise ValueError('npm package integrity required')
    target = environment('npm')
    (target / 'package.json').write_bytes(manifest_bytes)
    (target / 'package-lock.json').write_bytes(lock_bytes)
    record = {'lockSha256': hashlib.sha256(lock_bytes).hexdigest(), 'source': 'https://registry.npmjs.org/'}
    (target / 'source.json').write_text(json.dumps(record) + '\n', encoding='utf8')
    env = clean_env()
    # Use distinct empty files. npm rejects loading one file as both user and global config.
    user_config, global_config = target / 'user.npmrc', target / 'global.npmrc'
    user_config.touch(exist_ok=False)
    global_config.touch(exist_ok=False)
    cmd = ['npm.cmd' if os.name == 'nt' else 'npm', 'ci', '--ignore-scripts', '--no-audit', '--no-fund',
           '--registry=https://registry.npmjs.org/', '--userconfig=' + str(user_config), '--globalconfig=' + str(global_config)]
    subprocess.run(cmd, cwd=str(target), env=env, check=True)
    (target / 'complete').write_text('ok\n', encoding='utf8')
    print(json.dumps({'environment': str(target), **record}, ensure_ascii=False))


class HTTPSOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        check_url(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def check_url(url):
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme != 'https' or not parsed.hostname or parsed.username or parsed.password or parsed.fragment:
        raise ValueError('HTTPS URL without credentials or fragment required')


def regular(path):
    return path.is_file() and not path.is_symlink()


def objects(root):
    return directory(root / 'objects')


def listing(root):
    result = []
    for path in sorted(objects(root).iterdir()):
        if DIGEST.fullmatch(path.name) and regular(path):
            result.append({'sha256': path.name, 'size': path.stat().st_size})
    return result


def hash_file(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def fetch_locked(args, root):
    check_url(args.url)
    if (len(args.url) > 8192 or not DIGEST.fullmatch(args.sha256) or not 1 <= len(args.name) <= 200 or
            not 1 <= len(args.version) <= 200 or not 1 <= args.max_bytes <= ITEM_LIMIT):
        raise ValueError('valid name, version, SHA-256 and size limit required')
    store = objects(root)
    destination = store / args.sha256
    project_parent = None
    if args.project_name:
        if not re.fullmatch(r'[a-z][a-z0-9-]{0,31}', args.project_name) or args.project_name in ('.', '..'):
            raise ValueError('invalid project name')
        project_parent = directory(Path.cwd().resolve() / 'imports')
        if (project_parent / args.project_name).exists() or (project_parent / args.project_name).is_symlink():
            raise ValueError('project import already exists')
    present = destination.exists() or destination.is_symlink()
    cache_need = 0 if present else args.max_bytes
    project_need = (destination.stat().st_size if present and regular(destination) else args.max_bytes) if project_parent else 0
    if project_parent and store.stat().st_dev == project_parent.stat().st_dev:
        if shutil.disk_usage(store).free < cache_need + project_need:
            raise ValueError('insufficient disk space for cache and project copy')
    elif shutil.disk_usage(store).free < cache_need or (project_parent and shutil.disk_usage(project_parent).free < project_need):
        raise ValueError('insufficient disk space')
    if present:
        if not regular(destination) or not 0 < destination.stat().st_size <= args.max_bytes or hash_file(destination) != args.sha256:
            raise ValueError('cache object invalid or exceeds size limit')
    else:
        used = sum(item['size'] for item in listing(root))
        if used + args.max_bytes > LIMIT:
            raise ValueError('cache capacity exceeded; preview gc first or use a lower size limit')
        fd, temporary = tempfile.mkstemp(prefix='.download-', dir=store)
        try:
            with os.fdopen(fd, 'wb') as out:
                request = urllib.request.Request(args.url, headers={'User-Agent': 'phonehw-deps/1'})
                with urllib.request.build_opener(HTTPSOnly()).open(request, timeout=30) as response:
                    check_url(response.geturl())
                    digest, total = hashlib.sha256(), 0
                    while True:
                        chunk = response.read(65536)
                        if not chunk:
                            break
                        total += len(chunk)
                        if total > args.max_bytes:
                            raise ValueError('download exceeds size limit')
                        digest.update(chunk)
                        out.write(chunk)
                    if not total or digest.hexdigest() != args.sha256:
                        raise ValueError('SHA-256 mismatch')
            try:
                os.link(temporary, destination)
            except FileExistsError:
                if not regular(destination) or hash_file(destination) != args.sha256:
                    raise ValueError('conflicting cache object')
        finally:
            os.unlink(temporary)
    # Query parameters of signed download links must not enter the persistent log.
    origin = urllib.parse.urlsplit(args.url)._replace(query='').geturl()
    record = {'sha256': args.sha256, 'name': args.name, 'version': args.version, 'url': origin}
    data = json.dumps(record, ensure_ascii=False, sort_keys=True).encode('utf8') + b'\n'
    metadata = directory(root / 'records') / (hashlib.sha256(data).hexdigest() + '.json')
    try:
        with metadata.open('xb') as out:
            out.write(data)
    except FileExistsError:
        if not regular(metadata) or metadata.read_bytes() != data:
            raise ValueError('conflicting provenance record')
    project_path = None
    if project_parent:
        project_dir = project_parent / args.project_name
        project_dir.mkdir(mode=0o700)
        project_path = project_dir / 'model.bin'
        created = False
        try:
            with destination.open('rb') as source, project_path.open('xb') as out:
                created = True
                shutil.copyfileobj(source, out, 1024 * 1024)
            if hash_file(project_path) != args.sha256:
                raise ValueError('project copy SHA-256 mismatch')
        except Exception:
            if created:
                project_path.unlink(missing_ok=True)
                project_dir.rmdir()
            raise
    print(json.dumps({'path': str(destination), 'projectPath': str(project_path) if project_path else None, **record}, ensure_ascii=False))


def with_lock(root, action):
    lock = root / '.operation-lock'
    try:
        lock.mkdir(mode=0o700)
    except FileExistsError:
        raise ValueError('dependency cache busy or stale lock; inspect .operation-lock')
    try:
        return action()
    finally:
        lock.rmdir()


def fetch(args):
    root = cache()
    return with_lock(root, lambda: fetch_locked(args, root))


def show(args):
    root = cache()
    records = []
    for path in sorted(directory(root / 'records').iterdir()):
        if re.fullmatch(r'[0-9a-f]{64}\.json', path.name) and regular(path) and path.stat().st_size <= 16384:
            data = path.read_bytes()
            if hashlib.sha256(data).hexdigest() + '.json' == path.name:
                try:
                    records.append(json.loads(data))
                except (ValueError, UnicodeDecodeError):
                    pass
    print(json.dumps({'objects': listing(root), 'records': records}, ensure_ascii=False, indent=2))


def gc(args):
    if not DIGEST.fullmatch(args.sha256):
        raise ValueError('valid SHA-256 required')
    root = cache()
    return with_lock(root, lambda: gc_locked(args, root))


def gc_locked(args, root):
    path = objects(root) / args.sha256
    if not regular(path) or hash_file(path) != args.sha256:
        raise ValueError('object missing or invalid')
    preview = {'sha256': args.sha256, 'size': path.stat().st_size}
    token = hashlib.sha256(json.dumps(preview, sort_keys=True).encode()).hexdigest()
    if args.apply:
        if args.apply != token:
            raise ValueError('preview token mismatch')
        path.unlink()
    print(json.dumps({**preview, 'preview': token, 'deleted': bool(args.apply)}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    p = commands.add_parser('fetch', help='download a pinned HTTPS resource to the shared cache')
    p.add_argument('url'); p.add_argument('--name', required=True); p.add_argument('--version', required=True)
    p.add_argument('--sha256', required=True); p.add_argument('--max-bytes', type=int, required=True)
    p.add_argument('--project-name', help='also copy to imports/NAME/model.bin'); p.set_defaults(run=fetch)
    p = commands.add_parser('list', help='list cache objects and source records'); p.set_defaults(run=show)
    p = commands.add_parser('gc', help='preview or remove one cached object')
    p.add_argument('sha256'); p.add_argument('--apply', metavar='PREVIEW'); p.set_defaults(run=gc)
    p = commands.add_parser('python', help='create a project-local venv from a pinned requirements lock')
    p.add_argument('lock'); p.set_defaults(run=install_python)
    p = commands.add_parser('npm', help='create a project-local npm environment from a pinned lock')
    p.add_argument('manifest'); p.add_argument('lock'); p.set_defaults(run=install_npm)
    args = parser.parse_args()
    try:
        args.run(args)
    except (OSError, ValueError, UnicodeError, subprocess.CalledProcessError) as exc:
        print('deps: ' + str(exc), file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
