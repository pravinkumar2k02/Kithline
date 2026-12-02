# Builds and runs the server on this computer without Docker. Needs Java 17 or newer.
# Data (database, files, keys) is kept in .\kithline-data. Press Ctrl+C to stop.
param(
    [string]$DataDir = (Join-Path (Get-Location) 'kithline-data'),
    # Host or IP of a TURN relay (coturn or scripts\dev-turn) and its shared secret, for calls across networks.
    [string]$TurnHost = '',
    [string]$TurnSecret = ''
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    $env:KITHLINE_SERVER_ONLY = 'true'
    & .\gradlew.bat :server:installDist --console=plain -q
    if ($LASTEXITCODE -ne 0) { throw 'The server did not build.' }
    $buildRoot = (& .\gradlew.bat :server:properties --console=plain -q | Select-String '^buildDir: ').ToString().Substring(10)
} finally {
    Pop-Location
}
$env:KITHLINE_DATA_DIR = $DataDir
if ($TurnHost) {
    if (-not $TurnSecret) { throw 'Give -TurnSecret together with -TurnHost.' }
    $env:KITHLINE_TURN_URLS = "turn:${TurnHost}:3478?transport=udp"
    $env:KITHLINE_STUN_URLS = "stun:${TurnHost}:3478"
    $env:KITHLINE_TURN_SECRET = $TurnSecret
}
& (Join-Path $buildRoot 'install\kithline-server\bin\kithline-server.bat')
