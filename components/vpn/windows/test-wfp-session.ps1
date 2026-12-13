param([Parameter(Mandatory = $true)][string]$Source)
$ErrorActionPreference = 'Continue'
$log = Join-Path $Source 'session-test.log'
$p = $null
function Ctl([string]$Command) {
    & (Join-Path $Source 'GlassVpnService.exe') --ctl $Command | ConvertFrom-Json
}
function Filters {
    $xmlPath = Join-Path $env:TEMP 'glassvpn-session-filters.xml'
    netsh wfp show filters file=$xmlPath | Out-Null
    [xml]$xml = Get-Content $xmlPath -Raw
    $nodes = $xml.SelectNodes("//*[local-name()='item'][*[local-name()='displayData']/*[local-name()='name']='Glass VPN runtime']")
    Remove-Item $xmlPath -Force -ErrorAction SilentlyContinue
    return $nodes.Count
}
try {
    Stop-Service GlassVPN -Force
    (Get-Service GlassVPN).WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30))
    $p = Start-Process -FilePath (Join-Path $Source 'GlassVpnService.exe') -ArgumentList '--console' -RedirectStandardOutput $log -RedirectStandardError "$log.err" -PassThru
    Start-Sleep 4
    $started = Ctl 'session-start'
    if (-not $started.ok -or -not $started.session -or -not $started.wfp) { throw 'session did not start' }
    $stopped = Ctl 'session-stop'
    if (-not $stopped.ok -or $stopped.session -or $stopped.wfp) { throw 'session did not stop cleanly' }
    if ((Filters) -ne 0) { throw 'filters remain after clean stop' }
    $restarted = Ctl 'session-start'
    if (-not $restarted.ok) { throw 'session did not restart' }
    Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue
    $p = $null
    Start-Sleep 2
    $p = Start-Process -FilePath (Join-Path $Source 'GlassVpnService.exe') -ArgumentList '--console' -RedirectStandardOutput $log -RedirectStandardError "$log.err" -PassThru
    Start-Sleep 4
    if ((Filters) -ne 0) { throw 'filters remain after service crash recovery' }
    Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue
    $p = $null
    $http = Invoke-WebRequest -Uri 'http://1.1.1.1/' -Method Head -UseBasicParsing -TimeoutSec 10
    "SUCCESS: filters removed after service crash recovery; HTTP=$($http.StatusCode)"
}
catch {
    "FAILED: $($_.Exception.Message)"
    & (Join-Path $env:USERPROFILE 'recover-glassvpn.ps1')
    exit 1
}
finally {
    if ($p) { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue }
    Start-Service GlassVPN -ErrorAction SilentlyContinue
    Start-Process -FilePath (Join-Path $env:ProgramFiles 'GlassVPN\GlassVPN.exe') -ErrorAction SilentlyContinue
}
