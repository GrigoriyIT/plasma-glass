$ErrorActionPreference = 'Stop'
$logPath = Join-Path $env:LOCALAPPDATA 'GlassVPN\start-groups.json'
if (-not (Test-Path $logPath)) { return }
$moves = Get-Content $logPath -Raw | ConvertFrom-Json
foreach ($move in $moves) {
    if ((Test-Path $move.Destination) -and (-not (Test-Path $move.Source))) {
        Move-Item $move.Destination $move.Source
    }
}
$machine = "$env:ProgramData\Microsoft\Windows\Start Menu\Programs"
$groups = 'Сеть', 'Браузеры', 'Офис и документы', 'Разработка', 'Медиа и общение', 'Файлы и загрузки', 'Оборудование', 'Система и обслуживание'
foreach ($group in $groups) {
    $path = Join-Path $machine $group
    if ((Test-Path $path) -and -not (Get-ChildItem $path -Force)) {
        Remove-Item $path -Force
    }
}
Remove-Item $logPath -Force
"restored=$($moves.Count)"
