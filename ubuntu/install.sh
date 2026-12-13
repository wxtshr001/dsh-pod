#!/bin/sh
set -eu

source_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
python=${PYTHON:-python3}
scope=${1:---user}

case "$scope" in
    --system)
        modules=$("$python" -c 'import sysconfig; print(sysconfig.get_path("purelib"))')
        commands=$("$python" -c 'import sysconfig; print(sysconfig.get_path("scripts"))')
        data=$("$python" -c 'import sysconfig; print(sysconfig.get_path("data"))')
        ;;
    --user)
        modules=$("$python" -c 'import site; print(site.getusersitepackages())')
        data=$("$python" -c 'import site; print(site.getuserbase())')
        commands=$data/bin
        ;;
    *) printf 'Usage: sh install.sh [--user|--system]\n' >&2; exit 2 ;;
esac

install -d "$data/include"
install -m 644 "$source_dir/native/phonehw_plugin.h" "$data/include/"
install -d "$modules/phonehw" "$commands" "$data/share/phonehw"
if [ "$(uname -m)" = aarch64 ] && [ -f "$source_dir/libphonehw.so.3" ]; then
    install -m 755 "$source_dir/libphonehw.so.3" "$modules/phonehw/"
else
    build=$(mktemp -d)
    trap 'rm -rf -- "$build"' EXIT HUP INT TERM
    sh "$source_dir/native/install.sh" "$build"
    install -m 755 "$build/lib/libphonehw.so.3" "$modules/phonehw/"
fi
install -m 644 "$source_dir/phonehw/"*.py "$modules/phonehw/"
install -m 644 "$source_dir/phone_sensors.py" "$modules/phone_sensors.py"
install -m 644 "$source_dir/phonehw.dsh.patch.yml" "$data/share/phonehw/phonehw.dsh.patch.yml"
install -m 755 "$source_dir/phonehw-cli" "$commands/phonehw"
printf 'phonehw CLI: %s/phonehw\nDSH overlay: %s/share/phonehw/phonehw.dsh.patch.yml\n' "$commands" "$data"
