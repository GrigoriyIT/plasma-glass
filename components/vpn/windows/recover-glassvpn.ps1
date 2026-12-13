$ErrorActionPreference = 'Continue'
$log = Join-Path $env:ProgramData 'GlassVPN-Backups\recovery.log'
New-Item -ItemType Directory -Force (Split-Path $log) | Out-Null
function Log($s) { $line = "$(Get-Date -Format o) $s"; Add-Content $log $line; Write-Host $line }

$source = @'
using System;
using System.Runtime.InteropServices;
public static class WfpCleanup {
    [DllImport("fwpuclnt.dll", CharSet=CharSet.Unicode)]
    static extern uint FwpmEngineOpen0(string server, uint auth, IntPtr info, IntPtr session, out IntPtr handle);
    [DllImport("fwpuclnt.dll")]
    static extern uint FwpmEngineClose0(IntPtr handle);
    [DllImport("fwpuclnt.dll")]
    static extern uint FwpmFilterDeleteByKey0(IntPtr handle, ref Guid key);
    public static int Delete(Guid[] keys) {
        IntPtr h;
        uint rc = FwpmEngineOpen0(null, 10, IntPtr.Zero, IntPtr.Zero, out h);
        if (rc != 0) throw new System.ComponentModel.Win32Exception((int)rc);
        int count = 0;
        try {
            for (int i = 0; i < keys.Length; i++) {
                rc = FwpmFilterDeleteByKey0(h, ref keys[i]);
                if (rc != 0) throw new System.ComponentModel.Win32Exception((int)rc);
                count++;
            }
        } finally { FwpmEngineClose0(h); }
        return count;
    }
}
'@
Add-Type -TypeDefinition $source -Language CSharp

try {
    Log 'recovery started'
    Stop-Service GlassVPN -Force -ErrorAction SilentlyContinue
    Get-Process GlassVPN, GlassVpnService, sing-box, xray -ErrorAction SilentlyContinue |
        Stop-Process -Force -ErrorAction SilentlyContinue
    $xmlPath = Join-Path $env:TEMP 'glassvpn-wfp-filters.xml'
    netsh wfp show filters file=$xmlPath | Out-Null
    [xml]$xml = Get-Content $xmlPath -Raw
    $nodes = $xml.SelectNodes("//*[local-name()='item'][*[local-name()='displayData']/*[local-name()='name']='Glass VPN runtime']/*[local-name()='filterKey']")
    $keys = @($nodes | ForEach-Object { [Guid]::Parse($_.InnerText) })
    if ($keys.Count) {
        $deleted = [WfpCleanup]::Delete($keys)
        Log "deleted Glass VPN WFP filters: $deleted"
    } else {
        Log 'no leftover Glass VPN filters found'
    }
    Remove-Item $xmlPath -Force -ErrorAction SilentlyContinue
    Start-Service GlassVPN -ErrorAction Continue
    Start-Process -FilePath (Join-Path $env:ProgramFiles 'GlassVPN\GlassVPN.exe')
    Start-Sleep 5
    $r = Invoke-WebRequest -Uri 'http://1.1.1.1/' -Method Head -TimeoutSec 10 -UseBasicParsing
    Log "HTTP status=$($r.StatusCode); GlassVPN=$((Get-Service GlassVPN).Status)"
}
catch {
    Log "recovery error: $($_.Exception.Message)"
    Get-Process GlassVpnService, sing-box, xray -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
    exit 1
}
