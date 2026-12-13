#!/bin/sh
set -eu

source_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
prefix=${1:-/usr/local}
cc=${CC:-cc}
build=$(mktemp -d)
trap 'rm -rf -- "$build"' EXIT HUP INT TERM

"$cc" -std=c11 -O2 -Wall -Wextra -Werror -fPIC -shared -Wl,-soname,libphonehw.so.3 "$source_dir/phonehw.c" -o "$build/libphonehw.so.3"
install -d "$prefix/include" "$prefix/lib"
install -m 644 "$source_dir/phonehw_plugin.h" "$prefix/include/"
install -m 644 "$source_dir/phonehw.h" "$prefix/include/phonehw.h"
install -m 755 "$build/libphonehw.so.3" "$prefix/lib/libphonehw.so.3"
ln -sfn libphonehw.so.3 "$prefix/lib/libphonehw.so"
printf 'libphonehw installed to %s/lib\n' "$prefix"
