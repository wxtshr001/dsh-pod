"""Read-only local inspection. This tool has no publishing capability."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile

from pod_identity import NAME, APP_ID, VERSION


def require(value, message):
    if not value:
        raise ValueError(message)


def check_names(names):
    forbidden = ("/deepy-whale/", "/whale-girl/", "/pink-fish/", "/whale-girl.zip",
                 "/tool/pet_src/", "/tool/whale_src/", "/whale_island/covers/",
                 "/whale_island/cutouts/", "/.git/", "/key.properties")
    for name in names:
        require(not any(part in "/" + name.lower() for part in forbidden), name)
    require(any(n.endswith("assets/pets/orca-pet/pack.json") for n in names), "missing Orca")


def check_manifest(dump):
    version, code = VERSION.split("+")
    for marker in (f"package: name='{APP_ID}'", f"versionName='{version}'",
                   f"versionCode='{code}'", f"application-label:'{NAME}'"):
        require(marker in dump, "missing " + marker)
    require("application-debuggable" not in dump, "debug APK")
    require(re.search(r"^native-code:\s*'arm64-v8a'\s*$", dump, re.M), "unexpected ABI")


def check_public(name):
    require(name.casefold() not in {"dsh run", "dsh go", "dsh go plus"},
            "Public release blocked: upstream preview name. Resolve identity first.")


def source(root):
    host = root / "upstream"
    local = root / "phonehw"
    check_names({p.relative_to(host).as_posix() for p in host.rglob("*") if p.is_file()})
    brand = local / "dsh-go/branding"
    for folder, dest in (("android_res", "android/app/src/main/res"), ("assets", "assets")):
        for file in (brand / folder).rglob("*"):
            if file.is_file():
                path = host / "app" / dest / file.relative_to(brand / folder)
                require(file.read_bytes() == path.read_bytes(), f"asset mismatch: {path}")
    require((local / "LICENSE").read_bytes() == (host / "app/assets/licenses/AGPL-3.0.txt").read_bytes(),
            "AGPL text mismatch")
    launch = host / "app/android/app/src/main/assets"
    registration = (launch / "phonehw-register.mjs").read_text("utf8")
    for file in ("index.mjs", "cordis.patch.yml", "package.json"):
        data = (local / "dsh-go/skills/phonehw-native/hub" / file).read_bytes().replace(b"\r\n", b"\n")
        require(hashlib.sha256(data).hexdigest() in registration, "Hub mismatch: " + file)
    require((launch / "phonehw-run.sh").is_file(), "missing first-launch hook")
    gradle = (host / "app/android/app/build.gradle.kts").read_text("utf8")
    for marker in (f'applicationId = "{APP_ID}"', 'isDebuggable = false', 'DSH_POD_KEY_PROPERTIES',
                   'buildConfigField("boolean", "PHONEHW", "true")'):
        require(marker in gradle, "missing " + marker)
    require("ccch1mneyyy" in (host / "app/lib/state/pod_info.dart").read_text("utf8"), "missing credit")


def apk(path, cert, root):
    def run(cmd, *args):
        name = cmd + ".bat" if os.name == "nt" and cmd == "apksigner" else cmd
        return subprocess.check_output([name, *args, str(path)], encoding="utf8", errors="replace")
    cert = cert.lower().replace(":", "")
    require(re.fullmatch("[a-f0-9]{64}", cert), "expected signing certificate SHA-256")
    signature = run("apksigner", "verify", "--verbose", "--print-certs")
    require(re.findall(r"Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]+)", signature) == [cert]
            and "android debug" not in signature.lower(), "wrong signing identity")
    check_manifest(run("aapt", "dump", "badging"))
    with ZipFile(path) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "duplicate APK entries")
        check_names(names)
        for file in ("phonehw-register.mjs", "phonehw-run.sh", "phonehw-bootstrap.tgz", "phonehw-install.sh"):
            require("assets/" + file in names, "missing PhoneHW startup asset: " + file)
        digest = hashlib.sha256(archive.read("assets/phonehw-bootstrap.tgz")).hexdigest()
        require(digest.encode() in archive.read("assets/phonehw-install.sh"), "PhoneHW installer mismatch")
        for name in ("lib/arm64-v8a/libphonehw_host.so", "lib/arm64-v8a/libphonehw_runner.so",
                     "lib/arm64-v8a/libtawcroot.so", "assets/phonehw-ubuntu-0.3.tgz"):
            require(name in names, name)
        for name in ("assets/licenses/AGPL-3.0.txt", "assets/pets/orca-pet/pack.json"):
            require(archive.read("assets/flutter_assets/" + name) ==
                    (root / "upstream/app" / name).read_bytes(), name)
    with path.open("rb") as data:
        print(hashlib.file_digest(data, "sha256").hexdigest(), path.name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--cert-sha256", default="")
    parser.add_argument("--public", action="store_true")
    args = parser.parse_args()
    source(args.root)
    if args.public:
        check_public(NAME)
        require(args.apk, "a signed APK is required")
    if args.apk:
        apk(args.apk, args.cert_sha256, args.root)
    print("Local checks passed. No publication performed.")
