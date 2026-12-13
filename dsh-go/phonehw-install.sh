#!/bin/sh
# Invoked inside the guest before DSH starts. No network, package manager or device permissions.
set -eu
exec python3 -I -S - "$1" <<'PY'
from hashlib import sha256
from io import BytesIO
import json
import os
from pathlib import Path
import sys
import tarfile
import tempfile

home = Path.home()
base = Path('/opt/phonehw')
roots = {
    'base': base,
    'python': home / ('.local/lib/python%d.%d/site-packages' % sys.version_info[:2]),
    'bin': Path('/usr/local/bin'),
    'share': home / '.local/share/phonehw',
    'skill': home / '.dsh/skills/phonehw-native',
}
state = base / '.pod-files.json'


def digest(data):
    return sha256(data).hexdigest()


def ensure_safe(path):
    if path.is_symlink() or path.resolve() != path or (path.exists() and not path.is_file()):
        raise ValueError('unexpected link or non-file: ' + str(path))


def replace(path, data, mode):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    # Each replacement is atomic. A retry accepts either the old digest or the new one.
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        pending = Path(tmp) / 'file'
        pending.write_bytes(data)
        pending.chmod(mode)
        pending.replace(path)


payload = Path(sys.argv[1]).read_bytes()
if digest(payload) != '@BUNDLE_SHA256@':
    raise SystemExit('PhoneHW: invalid asset checksum')
ensure_safe(state)
previous = json.loads(state.read_text()) if state.exists() else {}
pending = []
current = {}
with tarfile.open(fileobj=BytesIO(payload), mode='r:gz') as archive:
    for entry in archive:
        kind, relative = entry.name.split('/', 1)
        if not entry.isfile() or not relative or relative.startswith('/') or '..' in relative.split('/'):
            raise ValueError('invalid PhoneHW payload')
        dest = roots[kind] / relative
        ensure_safe(dest)
        data = archive.extractfile(entry).read()
        checksum = digest(data)
        current[entry.name] = checksum
        mode = 0o755 if entry.name in ('base/page', 'bin/phonehw') or relative.endswith('.sh') else 0o644
        if dest.exists():
            actual = digest(dest.read_bytes())
            if actual == checksum:
                if mode == 0o755 and not os.access(dest, os.X_OK):
                    pending.append((dest, data, mode))
                continue
            if previous.get(entry.name) != actual:
                raise SystemExit('PhoneHW: preserving local changes to ' + entry.name)
        pending.append((dest, data, mode))

for path, data, mode in pending:
    replace(path, data, mode)
if previous != current:
    replace(state, json.dumps(current, sort_keys=True).encode(), 0o600)
PY
