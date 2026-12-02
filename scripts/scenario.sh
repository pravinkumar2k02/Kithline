#!/usr/bin/env sh
# Two clients and a real server on this computer: messages, offline delivery, verification, a file
# and call setup (call media simulated). Needs JDK 17 or newer.
set -eu
cd "$(dirname -- "$0")/.."
KITHLINE_SERVER_ONLY=true ./gradlew :core-engine:test --tests 'app.kithline.engine.ScenarioTest' --rerun --console=plain --info |
    grep -E 'Kithline scenario|  • |BUILD|FAIL'
