# Operator attestation: mark an account's phone number as verified after confirming, in person or
# through another trusted channel, that its owner really holds that number.
param(
    [Parameter(Mandatory = $true)][string]$AccountId,
    [string]$DataDir = (Join-Path (Get-Location) 'kithline-data'),
    [int]$Port = 8443
)
$ErrorActionPreference = 'Stop'
$id = ($AccountId.ToUpper() -replace '^KL-', '') -replace '[-\s]', ''
$token = (Get-Content (Join-Path $DataDir 'admin.token') -Raw).Trim()
# The certificate is self-signed; this request never leaves this computer.
$status = & curl.exe --silent --insecure --output NUL --write-out '%{http_code}' -X POST -H "Authorization: Bearer $token" "https://127.0.0.1:$Port/admin/verify-number/$id"
if ($status -eq '204') { Write-Output "Verified." } else { Write-Output "Refused (HTTP $status). Has the account set a number?" }
