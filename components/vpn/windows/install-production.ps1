param(
    [Parameter(Mandatory = $true)][string]$Source,
    [string]$TaskName = 'GlassVPN-Production-Install'
)

$ErrorActionPreference = 'Stop'
$Name = 'GlassVPN'
$Dir = Join-Path $env:ProgramFiles 'GlassVPN'
$Data = Join-Path $env:ProgramData 'GlassVPN'
$RunKey = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Run'
$Shortcut = Join-Path $env:ProgramData 'Microsoft\Windows\Start Menu\Programs\Glass VPN.lnk'
$Stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$Snapshot = Join-Path $env:ProgramData "GlassVPN-Backups\$Stamp"
$Log = Join-Path $Snapshot 'install.log'
$PreviousTray = $false
$PreviousRun = $null
$PreviousPath = $null
$PreviousService = $null

function Log([string]$Text) {
    $line = "$(Get-Date -Format o) $Text"
    Add-Content -Path $Log -Value $line
    Write-Host $line
}

function Stop-Glass {
    $svc = Get-Service $Name -ErrorAction SilentlyContinue
    if ($svc -and $svc.Status -ne 'Stopped') {
        Stop-Service $Name -Force
        $svc.WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30))
    }
    Get-Process GlassVPN, GlassVpnService, sing-box, xray -ErrorAction SilentlyContinue |
        Where-Object { $_.Path -like "$Dir\*" } | Stop-Process -Force -ErrorAction SilentlyContinue
}

function Start-Tray {
    Get-Process GlassVPN -ErrorAction SilentlyContinue | Stop-Process -Force
    Start-Sleep -Milliseconds 500
    Start-Process -FilePath (Join-Path $Dir 'GlassVPN.exe')
}

function Status {
    try { return (& (Join-Path $Dir 'glassvpnctl.cmd') status | ConvertFrom-Json) } catch { return $null }
}

function Wait-For([scriptblock]$Predicate, [int]$Seconds, [string]$Description) {
    $until = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $until) {
        if (& $Predicate) { return }
        Start-Sleep -Milliseconds 500
    }
    throw "Timeout: $Description"
}

function Assert-Session([bool]$Expected) {
    Wait-For { $s = Status; $s -and ([bool]$s.session -eq $Expected) -and ([bool]$s.wfp -eq $Expected) } 60 "session=$Expected"
    if (-not $Expected) {
        Wait-For { -not (Get-Process sing-box, xray -ErrorAction SilentlyContinue) } 30 'core processes to stop'
    }
}

function Restore-Previous {
    Log 'rollback started'
    Stop-Glass
    Remove-Item $Dir -Recurse -Force -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $Dir | Out-Null
    Copy-Item (Join-Path $Snapshot 'ProgramFiles\*') $Dir -Recurse -Force
    Remove-Item $Data -Recurse -Force -ErrorAction SilentlyContinue
    Copy-Item (Join-Path $Snapshot 'Data') $Data -Recurse -Force
    [Environment]::SetEnvironmentVariable('Path', $PreviousPath, 'Machine')
    if ($PreviousRun) { Set-ItemProperty $RunKey -Name $Name -Value $PreviousRun }
    else { Remove-ItemProperty $RunKey -Name $Name -ErrorAction SilentlyContinue }
    if (Test-Path (Join-Path $Snapshot 'Shortcut.lnk')) {
        Copy-Item (Join-Path $Snapshot 'Shortcut.lnk') $Shortcut -Force
    }
    if (-not (Get-Service $Name -ErrorAction SilentlyContinue)) {
        New-Service -Name $Name -BinaryPathName ('"{0}"' -f (Join-Path $Dir 'GlassVpnService.exe')) -StartupType Automatic | Out-Null
    }
    if ($PreviousService -and $PreviousService.StartType) {
        Set-Service $Name -StartupType $PreviousService.StartType
    }
    Start-Service $Name
    if ($PreviousTray) { Start-Tray }
    Log 'rollback complete'
}

try {
    if (-not ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole(
            [Security.Principal.WindowsBuiltInRole]::Administrator)) {
        throw 'Administrator rights are required'
    }
    New-Item -ItemType Directory -Force $Snapshot | Out-Null
    Start-Transcript -Path (Join-Path $Snapshot 'transcript.log') -Force | Out-Null
    $PreviousTray = [bool](Get-Process GlassVPN -ErrorAction SilentlyContinue)
    $PreviousRun = (Get-ItemProperty $RunKey -Name $Name -ErrorAction SilentlyContinue).$Name
    $PreviousPath = [Environment]::GetEnvironmentVariable('Path', 'Machine')
    $PreviousService = Get-Service $Name -ErrorAction SilentlyContinue
    if (Test-Path $Dir) { Copy-Item $Dir (Join-Path $Snapshot 'ProgramFiles') -Recurse -Force }
    if (Test-Path $Data) { Copy-Item $Data (Join-Path $Snapshot 'Data') -Recurse -Force }
    if (Test-Path $Shortcut) { Copy-Item $Shortcut (Join-Path $Snapshot 'Shortcut.lnk') -Force }
    $PreviousService | Export-Clixml (Join-Path $Snapshot 'service.xml')
    $PreviousRun | Export-Clixml (Join-Path $Snapshot 'autostart.xml')
    Log 'snapshot created'

    & (Join-Path $PSScriptRoot 'install.ps1') -Source $Source
    Start-Tray
    Start-Sleep 5
    Get-Process GlassVPN -ErrorAction SilentlyContinue | ForEach-Object { Log "tray process: pid=$($_.Id), path=$($_.Path)" }
    $manual = & (Join-Path $Dir 'glassvpnctl.cmd') session-start | ConvertFrom-Json
    Log "manual session-start: $([bool]$manual.ok), session=$($manual.session), wfp=$($manual.wfp), error=$($manual.error)"
    Wait-For { $s = Status; $s -and $s.session -and $s.wfp } 90 'new client session and WFP'
    Log 'session and WFP verified'

    & (Join-Path $Dir 'glassvpnctl.cmd') session-stop | Out-Null
    Assert-Session $false
    Log 'clean network session stop verified'
    & (Join-Path $Dir 'glassvpnctl.cmd') session-start | Out-Null
    Assert-Session $true

    Get-Process GlassVPN -ErrorAction SilentlyContinue | Stop-Process -Force
    Start-Sleep 15
    $afterCrash = Status
    if ($afterCrash.session -or $afterCrash.wfp) { throw 'tray crash did not release the network session' }
    Assert-Session $false
    Log 'tray crash cleanup verified'
    Start-Tray
    Assert-Session $true
    Log 'client restored after crash test'
    if (-not $PreviousTray) {
        Get-Process GlassVPN -ErrorAction SilentlyContinue | Stop-Process -Force
        Start-Sleep 15
        $inactive = Status
        if ($inactive.session -or $inactive.wfp) { throw 'inactive client state was not restored' }
        Assert-Session $false
        Log 'previously inactive client state restored'
    }
    Log 'SUCCESS: production installation and runtime checks passed'
}
catch {
    Log "installation or verification failed: $($_.Exception.Message)"
    Copy-Item "$env:ProgramData\GlassVPN\logs\service.log" (Join-Path $Snapshot 'failed-service.log') -ErrorAction SilentlyContinue
    Copy-Item "$env:LocalAppData\GlassVPN\app.log" (Join-Path $Snapshot 'failed-app.log') -ErrorAction SilentlyContinue
    Restore-Previous
    throw
}
finally {
    try { Stop-Transcript | Out-Null } catch { }
    Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
}
