#!/bin/sh
# One project, one DEX. Preserve the last working output on build failure.
set -eu
base=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
src=${1:?Java source directory}
out=${2:?DEX output}
export JAVA_HOME="$base/jdk" LANG=C.UTF-8
export PATH="$JAVA_HOME/bin:$PATH"
temp=$(mktemp -d "$(dirname "$out")/.dex.XXXXXX")
trap 'rm -rf -- "$temp"' EXIT
mkdir "$temp/classes"
# Require portable Java source paths for the javac argument file.
find "$src" -type f -name '*.java' > "$temp/sources"
if ! test -s "$temp/sources" || grep -qvE '^[a-zA-Z0-9_./$-]+\.java$' "$temp/sources"; then
    echo "Missing or unsupported Java source path" >&2
    exit 1
fi
javac -J-Xmx256m -J-XX:ActiveProcessorCount=4 -encoding UTF-8 -proc:none -source 8 -target 8 \
    -bootclasspath "$base/android.jar" -classpath "$base/phonehw-api.jar" -d "$temp/classes" @"$temp/sources"
jar cf "$temp/classes.jar" -C "$temp/classes" .
java -Xmx384m -XX:ActiveProcessorCount=4 -cp "$base/d8.jar" com.android.tools.r8.D8 \
    --min-api 31 --lib "$base/android.jar" --classpath "$base/phonehw-api.jar" \
    --output "$temp" "$temp/classes.jar"
test ! -e "$temp/classes2.dex" || { echo "Only a single DEX is supported" >&2; exit 1; }
mv "$temp/classes.dex" "$out"
sha256sum "$out"
