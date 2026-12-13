#!/bin/sh
set -eu
export PATH=/tmp:/usr/bin:/bin
export PHONEHW_CLI=/tmp/page DSH_BRIDGE_DIR=/tmp/dsh-go-bridge
cd /tmp
node -v
exec node test/ac-remote.integration.test.mjs