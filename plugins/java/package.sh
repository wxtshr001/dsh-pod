#!/bin/bash
# Run under WSL after building the Android AAR. Private local tooling only.
set -euo pipefail
cd "$(dirname "$0")/../.."
sdk=${PHONEHW_SDK:-/mnt/d/Android/Sdk}
root=$(mktemp -d)
trap 'rm -rf -- "$root"' EXIT
mkdir -p build/debs "$root/java"
for part in jre jdk; do
    sha=12f304e804de7a09dbcbe3e1c01a7dd3bcf37262a830bc9244fb7c6deb6c47ce
    if [[ "$part" == jdk ]]; then sha=dc5b03e4bd1a6192b8e3c7f4ac72f4b4e1e7bc6199927681cbee7a78ad9544c4; fi
    file="build/debs/$part.deb"
    if ! echo "$sha  $file" | sha256sum -c --status; then
        curl -fsSL --retry 2 "${MIRROR:-https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports}/pool/main/o/openjdk-17/openjdk-17-$part-headless_17.0.21.1%2B2-1~24.04.1_arm64.deb" -o "$file"
    fi
    echo "$sha  $file" | sha256sum -c
    dpkg-deb -x "$file" "$root"
done
jdk="$root/java/jdk"
mv "$root/usr/lib/jvm/java-17-openjdk-arm64" "$jdk"
while read -r link; do
    cp --remove-destination "$root$(readlink "$link")" "$link"
done < <(find "$jdk" -lname '/etc/java-17-openjdk/*')
rm -f "$jdk/lib/src.zip" "$jdk/lib/security/cacerts"
cp "$sdk/build-tools/36.0.0/lib/d8.jar" "$sdk/platforms/android-36/android.jar" plugins/java/build-dex.sh "$root/java/"
python3 plugins/java/api.py build/phonehw-release.aar "$root/java/phonehw-api.jar"
tar -C "$root" --exclude=java/jdk/jmods -cf - java | gzip -1 > build/phonehw-java-arm64.tar.gz
