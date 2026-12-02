# Two clients and a real server on this computer: messages, offline delivery, verification, a file
# and call setup (call media simulated). Needs JDK 17 or newer.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    $env:KITHLINE_SERVER_ONLY = 'true'
    & .\gradlew.bat :core-engine:test --tests 'app.kithline.engine.ScenarioTest' --rerun --console=plain --info |
        Select-String -Pattern 'Kithline scenario', '  • ', 'BUILD', 'FAIL'
} finally {
    Pop-Location
}
