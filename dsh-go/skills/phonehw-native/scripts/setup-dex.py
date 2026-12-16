"""Explicit, optional ARM64 Ubuntu DEX compiler installation; not used by doctor/build."""
import argparse
import contextlib
import fcntl
import hashlib
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

BASE = Path('/opt/phonehw')
LICENSE = 'https://developer.android.com/studio/terms'
JDK = (
    'https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.21.1%2B2/'
    'OpenJDK17U-jdk_aarch64_linux_hotspot_17.0.21.1_2.tar.gz',
    192348076, '1d808f4b558e9de63d8ba3ead21ffc8b9de204894eff3c19d52c1480aa17cc58',
)
D8 = ('https://dl.google.com/android/repository/build-tools_r36_linux.zip',
      63737259, '5d9ac77fb6ff43d9da518a337b4fcf8f9097113df531d99ccefe80ef7ce8250b')
ANDROID = ('https://dl.google.com/android/repository/platform-36_r02.zip',
           65878410, '37607369a28c5b640b3a7998868d45898ebcb777565a0e85f9acf36f29631d2e')
FILES = ('build-dex.sh', 'd8.jar', 'android.jar', 'phonehw-api.jar',
         'jdk/bin/java', 'jdk/bin/javac', 'jdk/bin/jar')


def verify(path, pin):
    with path.open('rb') as file:
        if path.stat().st_size != pin[1] or hashlib.file_digest(file, 'sha256').hexdigest() != pin[2]:
            raise ValueError('download size or SHA-256 mismatch: ' + path.name)


def fetch(pin, path):
    print('Downloading ' + pin[0].rsplit('/', 1)[1], flush=True)
    subprocess.run(['curl', '--fail', '--silent', '--show-error', '--location',
                    '--proto', '=https', '--proto-redir', '=https', '--connect-timeout', '15',
                    '--retry', '2', '--retry-delay', '2', '--max-time', '300',
                    '--max-filesize', str(pin[1]), '--output', str(path), pin[0]], check=True)
    verify(path, pin)


def member(archive, name, destination):
    with zipfile.ZipFile(archive) as package:
        if package.namelist().count(name) != 1:
            raise ValueError('missing or duplicate SDK component: ' + name)
        with package.open(name) as src, destination.open('xb') as dst:
            shutil.copyfileobj(src, dst)


def probe(java):
    for name in FILES:
        path = java / name
        if not path.is_file() or not path.stat().st_size:
            raise ValueError('missing DEX compiler file: ' + str(path))
    with tempfile.TemporaryDirectory(prefix='phonehw-dex-probe-') as tmp:
        work = Path(tmp)
        src = work / 'src'
        src.mkdir()
        (src / 'Probe.java').write_text(
            'public final class Probe { public Object check('
            'android.content.Context c, io.github.localsensorbridge.DexPlugin p) { return p; } }\n',
            encoding='ascii')
        subprocess.run(['sh', str(java / 'build-dex.sh'), 'src', 'probe.dex'], cwd=work,
                       stdout=subprocess.DEVNULL, check=True, timeout=90)
        with (work / 'probe.dex').open('rb') as file:
            if file.read(4) != b'dex\n':
                raise ValueError('compile probe did not produce DEX')


@contextlib.contextmanager
def setup_lock(base):
    fd = os.open(base / '.dex-setup.lock', os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


def setup(base=BASE, downloader=fetch, checker=probe, bundled=Path('/opt/dsh-go/phonehw/java')):
    java = base / 'java'
    with setup_lock(base):
        if java.exists() or java.is_symlink():
            checker(java)  # Do not overwrite an existing local installation, even if damaged.
            return
        if bundled.is_dir():
            checker(bundled)
            java.symlink_to(bundled, target_is_directory=True)
            return
        if platform.machine().lower() not in ('aarch64', 'arm64'):
            raise ValueError('optional DEX tools are for ARM64 Ubuntu only')
        wrapper = base / 'dex-sdk'
        if not all((wrapper / f).is_file() for f in ('build-dex.sh', 'phonehw-api.jar')):
            raise ValueError('missing Pod DEX API or wrapper; install a Pod build with optional DEX setup')
        if shutil.disk_usage(base).free < 900 * 1024 * 1024:
            raise ValueError('DEX setup needs at least 900 MiB free in the local environment')
        with tempfile.TemporaryDirectory(prefix='.dex-install-', dir=base) as work:
            work = Path(work)
            stage = work / 'java'
            stage.mkdir()
            for name in ('build-dex.sh', 'phonehw-api.jar'):
                shutil.copyfile(wrapper / name, stage / name)
            archive = work / 'sdk.archive'
            downloader(JDK, archive)
            expanded = work / 'jdk'
            expanded.mkdir()
            with tarfile.open(archive, 'r:gz') as data:
                data.extractall(expanded, filter='data')
            archive.unlink()
            candidates = list(expanded.iterdir())
            if len(candidates) != 1 or not (candidates[0] / 'bin/javac').is_file():
                raise ValueError('invalid JDK layout')
            candidates[0].rename(stage / 'jdk')
            for pin, signed_path, filename in (
                    (D8, 'android-16/lib/d8.jar', 'd8.jar'),
                    (ANDROID, 'android-36/android.jar', 'android.jar')):
                downloader(pin, archive)
                member(archive, signed_path, stage / filename)
                archive.unlink()
            checker(stage)
            if java.exists() or java.is_symlink():
                raise FileExistsError('DEX location changed during setup; not replacing it')
            stage.rename(java)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument('--accept-android-sdk-license', action='store_true',
                       help='set only after the user accepts ' + LICENSE)
    modes.add_argument('--probe', action='store_true', help='compile a small local probe without network')
    args = parser.parse_args()
    try:
        if args.probe:
            probe(BASE / 'java')
        else:
            setup()
        print('DEX compilation verified: /opt/phonehw/java', flush=True)
    except (ValueError, OSError, subprocess.SubprocessError, tarfile.TarError, zipfile.BadZipFile) as err:
        print('DEX compilation unavailable: ' + str(err), file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
