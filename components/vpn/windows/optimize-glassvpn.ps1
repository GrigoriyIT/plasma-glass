$ErrorActionPreference = 'Stop'
$root = 'C:\Users\hangman\src\plasma-glass\components\vpn\windows'
$backup = Join-Path $env:ProgramData 'GlassVPN-Backups\optimization'
New-Item -ItemType Directory -Force $backup | Out-Null
$log = Join-Path $backup 'optimization.log'
function Log($s) { $line = "$(Get-Date -Format o) $s"; Add-Content $log $line; Write-Host $line }

$runKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
$internet = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings'
$state = [ordered]@{}
$state.V2RayTunAutostart = (Get-ItemProperty $runKey -Name v2RayTun -ErrorAction SilentlyContinue).v2RayTun
$state.ProxyServer = (Get-ItemProperty $internet -Name ProxyServer -ErrorAction SilentlyContinue).ProxyServer
$state | ConvertTo-Json | Set-Content (Join-Path $backup 'previous-state.json')

if ($state.V2RayTunAutostart) {
    Get-Process v2RayTun -ErrorAction SilentlyContinue | Stop-Process -Force
    Remove-ItemProperty $runKey -Name v2RayTun
    Log 'v2RayTun autostart disabled; executable left intact for rollback'
}
if ((Get-ItemProperty $internet -Name ProxyEnable).ProxyEnable -eq 0 -and $state.ProxyServer) {
    Remove-ItemProperty $internet -Name ProxyServer
    Log 'inactive WinHTTP proxy value removed'
}

$msi = Join-Path $root 'GlassVPN-0.4.0.msi'
if (-not (Test-Path $msi)) { throw 'release MSI is missing' }
$snapshots = Get-ChildItem "$env:ProgramData\GlassVPN-Backups" -Directory |
    Where-Object { $_.Name -match '^\d{8}-\d{6}$' } | Sort-Object Name -Descending
$keep = @($snapshots | Select-Object -First 2).FullName
foreach ($dir in $snapshots | Where-Object { $_.FullName -notin $keep }) {
    Remove-Item $dir.FullName -Recurse -Force
    Log "old failed snapshot removed: $($dir.Name)"
}
foreach ($path in @((Join-Path $root 'out'), (Join-Path $root 'bin'))) {
    if (Test-Path $path) {
        Remove-Item $path -Recurse -Force
        Log "generated files removed: $path"
    }
}
Get-ChildItem (Join-Path $root 'src') -Directory | ForEach-Object {
    foreach ($name in 'bin', 'obj') {
        $path = Join-Path $_.FullName $name
        if (Test-Path $path) { Remove-Item $path -Recurse -Force }
    }
}
Log "build intermediates removed; MSI and sources retained; free GB=$([math]::Round((Get-PSDrive C).Free/1GB,1))"
