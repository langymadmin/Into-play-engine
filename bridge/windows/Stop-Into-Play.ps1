# Stop the engine that Start-Into-Play.ps1 started (it has no window to close).
#
#   powershell -ExecutionPolicy Bypass -File bridge\windows\Stop-Into-Play.ps1

# The "Stop Into Play" icon runs it hidden with -Box: said in a box instead.
param([int]$Port = 8099, [switch]$Box)

function Say($msg) {
    if ($Box) {
        Add-Type -AssemblyName System.Windows.Forms
        [System.Windows.Forms.MessageBox]::Show($msg, "Into Play", "OK", "Information") | Out-Null
    } else { Write-Host "  $msg" }
}

# The keeper first (Keep-Table.ps1), or it starts the tunnel again.
Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like "*Keep-Table.ps1*" } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }

# The tunnel too, if Start-Into-Play started one.
Get-CimInstance Win32_Process -Filter "Name='cloudflared.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like "*into-play.yml*" } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }

$ids = @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | ForEach-Object { $_.OwningProcess })
# One that no longer answers keeps the engine's files open all the same.
$ids += @(Get-CimInstance Win32_Process -Filter "Name='java.exe' or Name='javaw.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -match "forge\.intoplay\.BridgeMain\s.*\s$Port\s*$" } | ForEach-Object { $_.ProcessId })
$ids = @($ids | Sort-Object -Unique)
if (-not $ids) { Say "Into Play was not running."; exit 0 }
$ids | ForEach-Object { Stop-Process -Id $_ -Force -ErrorAction SilentlyContinue }
Say "Into Play stopped. A game in progress was saved - the next start offers to resume it."
