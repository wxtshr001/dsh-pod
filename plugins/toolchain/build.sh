#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
# Prefer an explicit NDK sysroot or the build machine's pinned SDK. Keep the
# previous WSL default for existing local workflows.
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [[ -n "$sdk" ]]; then
    fallback="$sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
else
    fallback=/mnt/d/Android/Sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/sysroot
fi
src=${NDK_SYSROOT:-$fallback}/usr
src=$(realpath -m "$src")
for part in include/stdio.h lib/aarch64-linux-android/31/lib{c,dl,m,vulkan,log}.so; do
    [[ -s "$src/$part" ]] || {
        echo "Missing NDK API 31 sysroot component: $src/$part. Set NDK_SYSROOT to the NDK sysroot directory." >&2
        exit 2
    }
done
mkdir -p build/debs
out=$PWD/build/arm.tar.gz
dst=$(mktemp -d)
archive=$(mktemp "$out.XXXXXXXX")
trap 'rm -rf -- "$dst"; rm -f -- "$archive"' EXIT
while read -r name sha path; do
    file=build/debs/$name.deb
    if ! echo "$sha  $file" | sha256sum -c --status; then
        curl -fsSL --retry 2 "${MIRROR:-https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports}/$path" -o "$file"
    fi
    echo "$sha  $file" | sha256sum -c
    dpkg-deb -x "$file" "$dst"
done < plugins/toolchain/packages.txt
cd "$dst"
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
tar cf - cc usr/lib sysroot usr/share/doc | gzip -1 > "$archive"
mv -f -- "$archive" "$out"