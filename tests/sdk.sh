#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
prefix=$(mktemp -d)
trap 'rm -rf -- "$prefix"' EXIT HUP INT TERM
export PYTHONUSERBASE="$prefix" PYTHONDONTWRITEBYTECODE=1
sh ubuntu/install.sh
"$prefix/bin/phonehw" --help >/dev/null
python3 tests/test_sdk.py -v
printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' | "$prefix/bin/phonehw" mcp | grep -q 'capabilities'
echo "Installed CLI and MCP discovery PASS"
