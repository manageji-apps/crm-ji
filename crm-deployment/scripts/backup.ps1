# Consistent logical backup of the CRM database (custom format, compressed). Usage: .\backup.ps1 [-OutDir ..\backups]
param([string]$OutDir = "$PSScriptRoot\..\backups", [string]$Db = 'crm', [string]$PgBin = 'C:\DevTools\PostgreSQL\18\bin')
$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force $OutDir | Out-Null
$env:PGPASSWORD = if ($env:PGPASSWORD) { $env:PGPASSWORD } else { 'Admin@123' }   # local development credential; use a secrets store elsewhere
$file = Join-Path $OutDir ("{0}-{1:yyyyMMdd-HHmmss}.dump" -f $Db, (Get-Date))
& "$PgBin\pg_dump.exe" -U postgres -h localhost -Fc -Z 6 -f $file $Db
if ($LASTEXITCODE -ne 0) { throw 'pg_dump failed' }
& "$PgBin\pg_restore.exe" --list $file | Out-Null            # a backup that cannot be listed is not a backup
if ($LASTEXITCODE -ne 0) { throw 'backup verification failed' }
Write-Host "Backup written and verified: $file ($([math]::Round((Get-Item $file).Length/1KB)) KB)"
Write-Host 'Object-store files (crm-backend\data\objects) must be copied with the same schedule.'
