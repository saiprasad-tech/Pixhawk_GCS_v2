# Power-cycles ArduPilot SITL on Windows, keeping its saved parameters (eeprom.bin).
# The Windows SITL build cannot restart itself after a reboot command (Linux SITL and real
# boards can), so HardwareScenariosTest calls this through GCS_SITL_RESTART to emulate one:
#   $env:GCS_SITL_RESTART = "C:\path\to\tools\sitl\restart_sitl.ps1"
#   $env:SITL_DIR = "C:\path\to\folder\with\ArduCopter.elf"
param(
    [string]$SitlDir = $env:SITL_DIR,
    [int]$Port = 5762
)
if (-not $SitlDir) { throw "Set SITL_DIR to the folder containing ArduCopter.elf" }
$owner = (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1).OwningProcess
if ($owner) { Stop-Process -Id $owner -Force; Start-Sleep -Seconds 1 }
$defaults = if (Test-Path (Join-Path $SitlDir 'hardware_like.parm')) { 'copter.parm,hardware_like.parm' } else { 'copter.parm' }
Start-Process -FilePath (Join-Path $SitlDir 'ArduCopter.elf') -WorkingDirectory $SitlDir -WindowStyle Hidden `
    -ArgumentList '--model', 'quad', '--home', '-35.363261,149.165230,584,353', '--speedup', '3', '--defaults', $defaults, '--serial0', 'udpclient:127.0.0.1:14599' `
    -RedirectStandardOutput (Join-Path $SitlDir 'out.txt') -RedirectStandardError (Join-Path $SitlDir 'err.txt')
Write-Output "SITL restarted (was pid $owner)"
