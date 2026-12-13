$ErrorActionPreference = 'Stop'
$machine = "$env:ProgramData\Microsoft\Windows\Start Menu\Programs"
$user = "$env:APPDATA\Microsoft\Windows\Start Menu\Programs"
$logPath = Join-Path $env:LOCALAPPDATA 'GlassVPN\start-groups.json'
$groups = [ordered]@{
    'Сеть' = @("$machine\Glass VPN.lnk", "$machine\AnyDesk")
    'Браузеры' = @("$machine\Microsoft Edge.lnk", "$machine\Google Chrome.lnk", "$machine\Firefox.lnk", "$machine\Yandex.lnk", "$machine\Приватный просмотр Firefox.lnk")
    'Офис и документы' = @("$machine\Microsoft Office", "$machine\ABBYY FineReader PDF", "$machine\Excel.lnk", "$machine\Word.lnk", "$machine\PowerPoint.lnk")
    'Разработка' = @("$user\Visual Studio Code", "$machine\Notepad++.lnk", "$machine\Windows PowerShell", "$user\Windows PowerShell")
    'Медиа и общение' = @("$machine\AIMP3", "$machine\K-Lite Codec Pack", "$user\Telegram Desktop")
    'Файлы и загрузки' = @("$machine\qBittorrent", "$machine\WinRAR", "$user\WinRAR", "$machine\Google Drive.lnk")
    'Оборудование' = @("$machine\HUAWEI Modem 3.5", "$machine\Kyocera", "$machine\Logi", "$machine\Logi Download Assistant")
    'Система и обслуживание' = @("$machine\BleachBit")
}
$moves = @()
foreach ($group in $groups.GetEnumerator()) {
    $destination = Join-Path $machine $group.Key
    New-Item -ItemType Directory -Force $destination | Out-Null
    foreach ($source in $group.Value) {
        if (-not (Test-Path $source)) { continue }
        $name = Split-Path $source -Leaf
        $target = Join-Path $destination $name
        if (Test-Path $target) { continue }
        Move-Item $source $target
        $moves += @{ Source = $source; Destination = $target }
    }
}
$oldVpn = Join-Path $user 'v2RayTun.lnk'
if (Test-Path $oldVpn) { Remove-Item $oldVpn -Force }
New-Item -ItemType Directory -Force (Split-Path $logPath) | Out-Null
$moves | ConvertTo-Json -Depth 3 | Set-Content $logPath
"moved=$($moves.Count); groups=$($groups.Count)"
