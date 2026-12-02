#!/usr/bin/env sh
# Builds and runs the server without Docker. Needs Java 17 or newer. Press Ctrl+C to stop.
# Optional: TURN_HOST and TURN_SECRET for calls across networks.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
data=${KITHLINE_DATA_DIR:-"$(pwd)/kithline-data"}
cd "$root"
KITHLINE_SERVER_ONLY=true ./gradlew :server:installDist --console=plain -q
build=$(KITHLINE_SERVER_ONLY=true ./gradlew :server:properties --console=plain -q | sed -n 's/^buildDir: //p')
export KITHLINE_DATA_DIR="$data"
if [ -n "${TURN_HOST:-}" ]; then
    export KITHLINE_TURN_URLS="turn:${TURN_HOST}:3478?transport=udp"
    export KITHLINE_STUN_URLS="stun:${TURN_HOST}:3478"
    export KITHLINE_TURN_SECRET="${TURN_SECRET:?set TURN_SECRET with TURN_HOST}"
fi
exec "$build/install/kithline-server/bin/kithline-server"
