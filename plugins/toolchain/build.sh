#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
mkdir -p build/debs
out=$PWD/build/arm.tar.gz
dst=$(mktemp -d)
trap 'rm -rf -- "$dst"' EXIT
while read -r name sha path; do
    file=build/debs/$name.deb
    if ! echo "$sha  $file" | sha256sum -c --status; then
        curl -fsSL --retry 2 "${MIRROR:-https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports}/$path" -o "$file"
    fi
    echo "$sha  $file" | sha256sum -c
    dpkg-deb -x "$file" "$dst"
done < plugins/toolchain/packages.txt
cd "$dst"
src=${NDK_SYSROOT:-/mnt/d/Android/Sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/sysroot}/usr
mkdir -p sysroot/usr/lib/aarch64-linux-android/31
cp -r "$src/include" sysroot/usr/
cp "$src"/lib/aarch64-linux-android/31/lib{c,dl,m,vulkan,log}.so sysroot/usr/lib/aarch64-linux-android/31/
cat > cc <<'EOF'
#!/bin/sh
set -eu
d=$(dirname "$0")
export LD_LIBRARY_PATH="$d/usr/lib/aarch64-linux-gnu:$d/usr/lib/llvm-18/lib"
export PATH="$d/usr/lib/llvm-18/bin:$PATH"
exec "$d/usr/lib/llvm-18/bin/clang" --target=aarch64-linux-android31 --sysroot="$d/sysroot" -fuse-ld=lld -nostdlib -Wl,-z,max-page-size=16384 -Wl,--no-undefined "$@" -lc -lm -ldl
EOF
tar cf - cc usr/lib sysroot | gzip -1 > "$out"