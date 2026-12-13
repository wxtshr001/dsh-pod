#!/bin/sh
set -eu
cd "$(dirname "$0")"
if [ "$#" -eq 0 ]; then
    exec sh "$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh" build
fi
version=$1
case "$version" in ''|*[!0-9]*) exit 2;; esac
temp=$(mktemp ./backend.XXXXXX)
trap 'rm -f "$temp"' EXIT
sh /opt/phonehw/toolchain/cc -shared -fPIC -O2 -I.. -DVERSION="$version" backend.c -o "$temp"
mv "$temp" backend.so
trap - EXIT
sha256sum backend.so
