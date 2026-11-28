# Stops whatever listens on the CRM ports (backend 8095, web 5173).
foreach ($port in 8095, 5173) {
  Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force; Write-Host "stopped $($_.OwningProcess) on $port" }
}
