"""Temporary app, synthetic payloads only. Does not grant camera or microphone."""
import argparse
import os
import json
import re
import tarfile
from pathlib import Path
import shlex
import subprocess
import uuid

os.chdir(Path(__file__).resolve().parent.parent)
parser = argparse.ArgumentParser()
parser.add_argument("--serial", required=True)
parser.add_argument("--plugins", type=Path, help="ARM64 toolchain archive for on-device plugin tests")
args = parser.parse_args()
adb = [str(Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb.exe"), "-s", args.serial]
package = "io.github.phonehwvalidation.ipc3"


def run(*args):
    return subprocess.check_output(adb + list(args), timeout=240).decode(errors="replace").strip()


def upload(path, command):
    tmp = "/data/local/tmp/phonehw-" + uuid.uuid4().hex
    try:
        run("push", path, tmp)
        run("shell", f"cat {tmp} | run-as {package} sh -c {shlex.quote(command)}")
    finally:
        run("shell", "rm", "-f", tmp)


def check_plugins(archive):
    upload(str(archive), "mkdir -p files/ubuntu/tmp/phonehw-toolchain && tar -xzf - -C files/ubuntu/tmp/phonehw-toolchain")
    with tarfile.open("build/plugin-test.tar", "w") as bundle:
        for name in ("plugin", "libphonehw.so.3"):
            bundle.add("build/" + name, name)
        bundle.add("plugins/test.sh")
        bundle.add("plugins/examples", filter=lambda entry: None if entry.name.endswith((".so", ".o")) else entry)
        bundle.add("ubuntu/native/phonehw_plugin.h", "plugins/phonehw_plugin.h")
    upload("build/plugin-test.tar", "tar xf - -C files/ubuntu/tmp && chmod 700 files/ubuntu/tmp/plugin")
    result = run("shell", "am", "instrument", "-w", "-r", "-e", "mode", "plugins",
                 package + "/io.github.localsensorbridge.Probe")
    print(result)
    host = re.search(r"host pid=(\d+)", result)
    calls = [json.loads(line) for line in result.splitlines() if line.startswith('{"pid"')]
    expected = ("hello-v1 Honor clock=", "hello-v2 reload clock=", "gpu: Adreno", "hello-v2 recovered clock=")
    if (not host or len(calls) != 4 or len({int(host[1]), *(c["pid"] for c in calls)}) != 5
            or not all(c["output"].startswith(prefix) for c, prefix in zip(calls, expected))
            or "64/64" not in calls[2]["output"]
            or not all(x in result for x in ("plugin_digest_mismatch", "plugin_exit_133",
                                             "plugin_timeout", "INSTRUMENTATION_CODE: -1"))):
        raise RuntimeError("Plugin verification failed")


if "package:" + package in run("shell", "pm", "list", "packages", "-u", "--user", "0").splitlines():
    raise RuntimeError("Refusing to replace an existing app")
result = run("install", "-t", "probe/build/outputs/apk/debug/probe-debug.apk")
if "Success" not in result:
    raise RuntimeError(result)
try:
    upload("../dsh-gpu-experiment/.cache/rootfs.tar.gz", "mkdir -p files/ubuntu && tar -xzf - -C files/ubuntu")
    if args.plugins:
        check_plugins(args.plugins)
    else:
        for path in ("build/guest", "build/libphonehw.so.3", "../phonehw-validation/dma/vk_dma_import"):
            dest = "files/ubuntu/tmp/" + Path(path).name
            upload(path, f"cat > {dest} && chmod 700 {dest}")
        result = run("shell", "am", "instrument", "-w", "-r", package + "/io.github.localsensorbridge.Probe")
        print(result)
        if result.count("PASS 24/24") != 3 or "DMA_BUF_SHARED_CONTENT_OK" not in result or "INSTRUMENTATION_CODE: -1" not in result:
            raise RuntimeError("IPC smoke test failed")
finally:
    print("Uninstall", package, run("uninstall", package))
