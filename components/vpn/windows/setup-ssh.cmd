<# : batch part
@echo off
rem Glass VPN for Windows: enable OpenSSH Server so the Mac can build and test over SSH.
rem Double-click this file. It asks for admin rights itself.
net session >nul 2>&1 || (
    powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
    exit /b
)
powershell -NoProfile -ExecutionPolicy Bypass -Command "iex ([IO.File]::ReadAllText('%~f0'))"
exit /b
#>
$ErrorActionPreference = 'Stop'
$key = 'ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAs3J25lk026fnhQELDQaslhNb3uSZMesHTcFx5gpzxS mac->windows-pc'
$report = Join-Path ([Environment]::GetFolderPath('Desktop')) 'glassvpn-ssh.txt'
Start-Transcript -Path $report -Force | Out-Null

try {
    Write-Host '== 1. OpenSSH Server'
    $cap = Get-WindowsCapability -Online -Name 'OpenSSH.Server*'
    if ($cap.State -ne 'Installed') { Add-WindowsCapability -Online -Name $cap.Name | Out-Null }
    Set-Service sshd -StartupType Automatic
    Start-Service sshd

    Write-Host '== 2. Firewall: TCP 22 inbound'
    if (-not (Get-NetFirewallRule -Name 'glassvpn-sshd' -ErrorAction SilentlyContinue)) {
        New-NetFirewallRule -Name 'glassvpn-sshd' -DisplayName 'OpenSSH Server (Glass VPN)' `
            -Enabled True -Direction Inbound -Protocol TCP -LocalPort 22 -Action Allow -Profile Any | Out-Null
    }

    Write-Host '== 3. Mac key'
    # Admin accounts read this file instead of ~/.ssh/authorized_keys.
    $adminKeys = Join-Path $env:ProgramData 'ssh\administrators_authorized_keys'
    if (-not (Test-Path $adminKeys) -or -not (Select-String -Path $adminKeys -SimpleMatch $key -Quiet)) {
        Add-Content -Path $adminKeys -Value $key -Encoding ascii
    }
    icacls $adminKeys /inheritance:r /grant 'Administrators:F' /grant 'SYSTEM:F' | Out-Null

    Write-Host '== 4. Default shell = PowerShell'
    New-ItemProperty -Path 'HKLM:\SOFTWARE\OpenSSH' -Name DefaultShell -Force -PropertyType String `
        -Value "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" | Out-Null
    Restart-Service sshd

    Write-Host ''
    Write-Host '== RESULT (send this to Claude)'
    Write-Host ('user: ' + $env:USERNAME)
    Write-Host ('whoami: ' + (whoami))
    Get-NetIPAddress -AddressFamily IPv4 |
        Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } |
        ForEach-Object { Write-Host ('ip: ' + $_.IPAddress + '  (' + $_.InterfaceAlias + ')') }
    Write-Host ('sshd: ' + (Get-Service sshd).Status)
    Write-Host ('windows: ' + (Get-CimInstance Win32_OperatingSystem).Caption + ' ' + [Environment]::OSVersion.Version)
}
catch {
    Write-Host ('ERROR: ' + $_) -ForegroundColor Red
}
finally {
    Stop-Transcript | Out-Null
    Write-Host ''
    Write-Host "Saved to $report"
    Read-Host 'Press Enter to close'
}
