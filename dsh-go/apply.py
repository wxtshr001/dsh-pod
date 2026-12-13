"""Stage the local PhoneHW build in a pinned DSH Go checkout for --side arm64."""
import argparse
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import zipfile


REVISION = "5f8d072ea3cc605270a377f5a484d5458d995bd1"
HERE = Path(__file__).resolve().parent
PATCH = HERE / "phonehw-side.patch"
AAR = HERE.parent / "build/phonehw-release.aar"
SDK = HERE.parent / "build/phonehw-ubuntu-0.3.tar.gz"


def stage(source, target):
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=target.parent) as temp:
        pending = Path(temp) / source.name
        shutil.copyfile(source, pending)
        pending.replace(target)


def stage_bridge(root):
    if not AAR.is_file() or not SDK.is_file():
        raise ValueError(f"build {AAR.name} and {SDK.name} first")
    with zipfile.ZipFile(AAR) as library:
        for lib in ("libphonehw_host.so", "libphonehw_runner.so"):
            library.getinfo(f"jni/arm64-v8a/{lib}")
    with tarfile.open(SDK) as package:
        files = {Path(entry.name) for entry in package if entry.isfile()}
        for required in ("install.sh", "libphonehw.so.3", "phonehw/_ipc.py"):
            if Path(required) not in files:
                raise ValueError(f"Ubuntu archive is missing {required}")

    output = root / "app/android/app/phonehw"
    output.mkdir(exist_ok=True)
    ignore = output / ".gitignore"
    if not ignore.exists():
        ignore.write_text("*\n", encoding="ascii")
    stage(AAR, output / AAR.name)
    stage(HERE / "side-manifest.xml", output / "AndroidManifest.xml")
    # Android's asset merger expands .gz files and strips their suffix.
    stage(SDK, output / "assets" / "phonehw-ubuntu-0.3.tgz")
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repo", type=Path)
    parser.add_argument("--check", action="store_true", help="only verify revision and patch compatibility")
    args = parser.parse_args()
    root = args.repo.resolve()
    git = ["git", "-C", str(root)]
    if subprocess.check_output(git + ["rev-parse", "HEAD"], text=True).strip() != REVISION:
        parser.error(f"expected DSH Go at {REVISION}")
    apply = git + ["apply"]
    patched = subprocess.run(apply + ["--check", "--reverse", PATCH], capture_output=True).returncode == 0
    if not patched:
        subprocess.run(apply + ["--check", PATCH], check=True)
    if args.check:
        print("PhoneHW patch already applied" if patched else "PhoneHW patch applies cleanly")
        return

    output = stage_bridge(root)
    if not patched:
        subprocess.run(apply + [PATCH], check=True)
    print(f"Staged {AAR.name} and {SDK.name} in {output}")


if __name__ == "__main__":
    main()
