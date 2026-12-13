#!/bin/sh
set -eu
cd /tmp/plugins
cc() {
    sh /tmp/phonehw-toolchain/cc -I. -O2 -fPIC -shared "$@"
}
run() {
    hash=$(sha256sum "$1")
    echo "$1 ${hash%% *}"
    /tmp/plugin "$1" "${hash%% *}" "$2"
}
echo "Guest $(uname -m) $(getconf GNU_LIBC_VERSION)"
cc examples/hello/main.c -o hello.so
run hello.so Honor
if /tmp/plugin hello.so 0000000000000000000000000000000000000000000000000000000000000000 bad; then exit 1; fi
cc -DVERSION=2 examples/hello/main.c -o hello.so
run hello.so reload
cc examples/gpu/plugin.c -lvulkan -o gpu.so
run gpu.so test
if run hello.so crash; then exit 1; fi
if run hello.so timeout; then exit 1; fi
run hello.so recovered
