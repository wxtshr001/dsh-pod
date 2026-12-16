"""Prepare a local, uncompiled Android source snapshot. No checkout, upload or signing."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
BASE = "94dec6671cd570ea8c168a8f4aa0dd8b01dadfe1"
INPUTS = ("app", "packages", "runtime", "sdk", "tooling", "docs/architecture.md",
          "LICENSE", "THIRD_PARTY_NOTICES.md", ".gitattributes", ".gitignore")
OMIT = ("packages/dartssh2/test/", "app/ios/", "app/ohos/", "tooling/ios/", "tooling/ohos/", "app/test/",
        "app/integration_test/", "app/tool/pet_src/", "app/tool/whale_src/",
        "app/assets/brand/", "app/assets/whale/", "app/assets/pets/", "app/assets/star/",
        "app/lib/ui/shell/brand_glyph.g.dart", "app/android/app/src/androidTest/",
        "app/android/app/src/test/")
LOCAL = {"app", "bridge", "compute", "docs", "dsh-go", "gradle", "licenses",
         "plugins", "probe", "tests", "ubuntu", ".gitattributes", ".gitignore",
         "gradle.properties", "gradlew", "gradlew.bat", "build.gradle.kts",
         "settings.gradle.kts", "build.ps1", "LICENSE", "README.md",
         "CHANGELOG.md", "NOTICE.md", "THIRD_PARTY_NOTICES.md", "PRIVACY.md", "SECURITY.md"}


def include(name):
    return (name.startswith(("app/", "packages/", "runtime/", "sdk/", "tooling/")) or name in INPUTS
            ) and not name.startswith(OMIT) and not name.endswith(".zip")


def checked(name):
    parts = name.lower().split("/")
    if (":" in name or "\\" in name or any(p in ("", ".", "..", ".git") for p in parts)
            or parts[-1].startswith(".env") or parts[-1] in ("key.properties", "local.properties",
                                                            "id_rsa", "id_ed25519")
            or parts[-1].endswith((".jks", ".keystore", ".p12", ".key", ".apk", ".aab",
                                    ".pem", ".idsig", ".bak", ".pyc"))):
        raise ValueError(f"Unsafe source path: {name}")
    return name


def export(upstream, dest):
    # Read tracked blobs at the pin. Never run checkout hooks or copy local settings.
    dest.mkdir()
    with tempfile.TemporaryFile() as stream:
        subprocess.run(["git", "-C", upstream, "archive", BASE, "--", *INPUTS],
                       stdout=stream, check=True)
        stream.seek(0)
        with tarfile.open(fileobj=stream) as archive:
            for item in archive:
                if item.isdir() or not include(item.name):
                    continue
                if not item.isfile():
                    raise ValueError(f"Unsupported source entry: {item.name}")
                path = dest / checked(item.name)
                path.parent.mkdir(parents=True, exist_ok=True)
                with archive.extractfile(item) as file, path.open("xb") as output:
                    shutil.copyfileobj(file, output)
                path.chmod(item.mode & 0o755)
    subprocess.run(["git", "apply", "--no-index", HERE / "phonehw-side.patch"], cwd=dest,
                   env=dict(os.environ, GIT_CEILING_DIRECTORIES=str(dest.parent)), check=True)
    if "BuildConfig.PHONEHW" not in next(dest.rglob("runtime/RuntimeController.kt")).read_text("utf8"):
        raise ValueError("PhoneHW patch did not apply")


def local_files():
    result = subprocess.check_output(["git", "ls-files", "-z", "--cached", "--others",
                                     "--exclude-standard"], cwd=ROOT)
    for name in result.decode().split("\0"):
        if not name or name.split("/")[0] not in LOCAL:
            continue
        path = ROOT / checked(name)
        if not path.exists() and not path.is_symlink():
            continue  # deleted from the working tree
        if not path.is_file() or path.resolve() != path:
            raise ValueError(f"Unexpected source link: {name}")
        yield path


def write_archive(root, output, names):
    verified = set()
    with ZipFile(output, "x", compression=ZIP_DEFLATED) as archive:
        for name in sorted(names):
            path = root / checked(name)
            if path.parent not in verified:
                if path.parent.resolve() != path.parent.absolute():
                    raise ValueError(name)
                verified.add(path.parent)
            if path.is_symlink():
                raise ValueError(name)
            info = ZipInfo(name)
            info.create_system = 3
            info.compress_type = ZIP_DEFLATED
            data = path.read_bytes()
            executable = data.startswith(b"#!") or path.name == "gradlew" or name.endswith(".sh")
            info.external_attr = (0o100755 if executable else 0o100644) << 16
            archive.writestr(info, data)


def prepare(repo, out):
    from branding.apply_orca_branding import stage_pod_assets
    from pod_services import stage_services
    from pod_identity import stage_identity
    from pod_bootstrap import stage_bootstrap
    from pod_dex_setup_ui import stage_dex_setup
    from first_use import stage_toolchains

    if out.exists():
        raise FileExistsError(f"Choose a fresh --out directory, preserving {out}")
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out.parent) as tmp:
        work = Path(tmp) / "snapshot"
        work.mkdir()
        host = work / "upstream"
        export(repo, host)
        stage_services(host)
        stage_pod_assets(host)
        stage_identity(host)
        stage_bootstrap(host)
        stage_dex_setup(host)
        stage_toolchains(host)
        for path in local_files():
            target = work / "phonehw" / path.relative_to(ROOT)
            target.parent.mkdir(parents=True, exist_ok=True)
            if path.name == "gradlew" or path.suffix in {".sh", ".patch"}:
                target.write_bytes(path.read_bytes().replace(b"\r\n", b"\n"))
            else:
                shutil.copyfile(path, target)
        for name in ("LICENSE", "NOTICE.md", "THIRD_PARTY_NOTICES.md",
                     "docs/RELEASE.md", "PRIVACY.md", "SECURITY.md"):
            if not (work / "phonehw" / name).is_file():
                raise ValueError(f"Missing disclosure: {name}")
        (work / "README.md").write_text(
            "# DSH Pod · 本地候选源码\n\n非官方衍生版，仅供内部验收，未公开发行。\n\n"
            f"基于 [DSH Go / ccch1mneyyy](https://github.com/ccch1mneyyy/dsh-Go/tree/{BASE})。\n\n"
            "upstream/ 已集成修改。见 [构建说明](phonehw/docs/RELEASE.md)、"
            "[署名](phonehw/NOTICE.md) 和 [许可证](phonehw/LICENSE)。\n", encoding="utf8")
        names = {p.relative_to(work).as_posix() for p in work.rglob("*") if p.is_file()}
        from audit_candidate import source
        source(work)
        archive = work / "DSH-Pod-local-source.zip"
        write_archive(work, archive, names)
        digest = hashlib.sha256(archive.read_bytes()).hexdigest()
        (work / "SHA256SUMS").write_bytes(f"{digest}  {archive.name}\n".encode())
        work.rename(out)
        print(f"{len(names)} files, {digest}  {out / archive.name}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repo", type=Path, help="local upstream Git repository containing " + BASE)
    parser.add_argument("--out", type=Path, default=ROOT / "build/dsh-pod")
    args = parser.parse_args()
    prepare(args.repo.resolve(), args.out.resolve())
