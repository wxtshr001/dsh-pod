#!/usr/bin/env bash
# Run in an extracted source snapshot on Linux x86_64. No upload or device access.
set -euo pipefail
cd "$(dirname "$0")/.."
host="$(cd ../upstream && pwd)"
mode="${1:-debug}"
case "$mode" in
  debug) unset DSH_POD_KEY_PROPERTIES ;;
  release) : "${DSH_POD_KEY_PROPERTIES:?External release signing properties required}" ;;
  *) echo 'usage: bash dsh-go/build-local.sh [debug|release]' >&2; exit 2 ;;
esac
[[ -f "$host/app/lib/state/pod_info.dart" ]] || { echo 'Use prepared sources' >&2; exit 1; }
: "${ANDROID_HOME:?Set ANDROID_HOME to an SDK with NDK 27.2.12479018}"
unset DSH_SIDE_BUILD DSH_RUN_BUILD
if [[ ${DSH_POD_DEX_WITNESS:-0} == 1 && ( "$mode" != debug || "${DSH_POD_TOOLS:-}" != base ) ]]; then
  echo 'The bundled DEX witness is restricted to debug/base builds' >&2
  exit 2
fi
# Build native payloads from this snapshot. Do not copy a previous host's build directory.
bash gradlew :bridge:assembleRelease
mkdir -p build
cp bridge/build/outputs/aar/bridge-release.aar build/phonehw-release.aar
aarch64-linux-gnu-gcc -std=c11 -O2 -fPIC -Wall -Wextra -Werror -Iubuntu/native \
  -shared -Wl,-soname,libphonehw.so.3 -Wl,--no-undefined ubuntu/native/phonehw.c -o build/libphonehw.so.3
aarch64-linux-gnu-gcc -std=c11 -O2 -Wall -Wextra -Werror -Iubuntu/native \
  probe/page.c build/libphonehw.so.3 -o build/page
tar --exclude=__pycache__ -czf build/phonehw-ubuntu-0.3.tar.gz -C ubuntu \
  install.sh phonehw-cli phone_sensors.py phonehw.dsh.patch.yml README.md native phonehw \
  -C ../build libphonehw.so.3 -C ../dsh-go ac-remote
python3 -B - "$host" <<'PY'
import os
import sys
from pathlib import Path
sys.path.insert(0, 'dsh-go')
from apply import stage_bridge
from first_use import bundle
output = stage_bridge(Path(sys.argv[1]))
bundle(output / "assets", Path("build"))
if os.environ.get("DSH_POD_DEX_WITNESS") == "1":
    from dex_witness import stage
    stage(Path(sys.argv[1]), output)
PY
tar --exclude=__pycache__ -czf build/phonehw-native.tar.gz -C dsh-go/skills phonehw-native
# Private offline development kit. Never silently redistribute Android SDK components.
unset PHONEHW_BUNDLED_TOOLS
tools="${DSH_POD_TOOLS:-}"
if [[ -z "$tools" ]]; then
  if [[ "$mode" == debug ]]; then tools=full; else tools=base; fi
fi
case "$tools" in
  base) ;;
  full)
    [[ "$mode" == debug ]] || { echo 'Full tools are for local debug builds only' >&2; exit 2; }
    NDK_SYSROOT="$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/sysroot" bash plugins/toolchain/build.sh
    PHONEHW_SDK="$ANDROID_HOME" bash plugins/java/package.sh
    export PHONEHW_BUNDLED_TOOLS="$PWD/build"
    ;;
  *) echo 'DSH_POD_TOOLS must be base or full' >&2; exit 2 ;;
esac
cd "$host"
bash runtime/build-runtime.sh arm64-v8a
python3 -I tooling/check_runtime_bundle.py arm64
if [[ $mode == release ]]; then python3 -I runtime/tawcroot/build.py; fi
cd app
flutter pub get --enforce-lockfile
flutter build apk --no-pub "--$mode" --flavor arm64 --target-platform android-arm64 \
  --dart-define=DSH_APP_VERSION=1.0.0+1 \
  "--dart-define=DSH_POD_SOURCE_URL=${DSH_POD_SOURCE_URL:-}"
