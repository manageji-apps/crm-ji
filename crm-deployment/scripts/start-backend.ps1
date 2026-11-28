# Builds (if needed) and starts the backend on http://localhost:8095. Stop with .\stop.ps1
param([switch]$Rebuild)
$ErrorActionPreference = 'Stop'
$be = Resolve-Path "$PSScriptRoot\..\..\crm-backend"
$jar = "$be\target\crm-backend-0.1.0.jar"
if ($Rebuild -or -not (Test-Path $jar)) { Push-Location $be; mvn -q -B -DskipTests package; Pop-Location }
Start-Process -FilePath java -ArgumentList '-jar', $jar -WorkingDirectory $be -RedirectStandardOutput "$be\target\run.log" -RedirectStandardError "$be\target\run.err" -WindowStyle Hidden
Write-Host 'Backend starting; log: crm-backend\target\run.log  health: http://localhost:8095/actuator/health'
