# Stops a server started on this computer, by the port it listens on.
param([int]$Port = 8443)
$owners = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue |
    Select-Object -ExpandProperty OwningProcess -Unique
if (-not $owners) {
    Write-Output "Nothing is listening on port $Port."
    return
}
foreach ($id in $owners) {
    $process = Get-Process -Id $id
    if ($process.ProcessName -like 'java*') {
        Stop-Process -Id $id -Confirm:$false
        Write-Output "Stopped the server (process $id)."
    } else {
        Write-Output "Port $Port belongs to $($process.ProcessName); left alone."
    }
}
