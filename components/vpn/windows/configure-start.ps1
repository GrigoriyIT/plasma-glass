$ErrorActionPreference = 'Stop'
$key = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Explorer\Advanced'
$statePath = Join-Path $env:LOCALAPPDATA 'GlassVPN\start-menu-before.json'
$values = 'TaskbarAl', 'TaskbarDa', 'TaskbarMn', 'ShowTaskViewButton', 'SearchboxTaskbarMode',
          'Start_Layout', 'Start_ShowRecentApps', 'Start_TrackDocs', 'Start_TrackProgs',
          'Start_IrisRecommendations', 'Start_ShowSuggestions'
$before = @{}
foreach ($name in $values) {
    $before[$name] = (Get-ItemProperty $key -Name $name -ErrorAction SilentlyContinue).$name
}
New-Item -ItemType Directory -Force (Split-Path $statePath) | Out-Null
$before | ConvertTo-Json | Set-Content $statePath
$settings = @{
    TaskbarAl = 1
    TaskbarDa = 0
    TaskbarMn = 0
    ShowTaskViewButton = 0
    SearchboxTaskbarMode = 0
    Start_Layout = 1
    Start_ShowRecentApps = 0
    Start_TrackDocs = 0
    Start_TrackProgs = 0
    Start_IrisRecommendations = 0
    Start_ShowSuggestions = 0
}
foreach ($entry in $settings.GetEnumerator()) {
    New-ItemProperty -Path $key -Name $entry.Key -Value $entry.Value -PropertyType DWord -Force | Out-Null
}
Stop-Process -Name explorer -Force -ErrorAction SilentlyContinue
Start-Sleep 2
if (-not (Get-Process explorer -ErrorAction SilentlyContinue)) { Start-Process explorer.exe }
Start-Sleep 4
Get-ItemProperty $key | Select-Object $values
