# One-time database setup (roles, databases, extensions). Run as a PostgreSQL superuser. Flyway creates the tables when the backend starts.
param([string]$PgBin = 'C:\DevTools\PostgreSQL\18\bin', [string]$Root = (Resolve-Path "$PSScriptRoot\..\..\crm-database\scripts"))
$ErrorActionPreference = 'Stop'
$env:PGPASSWORD = if ($env:PGPASSWORD) { $env:PGPASSWORD } else { 'Admin@123' }
& "$PgBin\psql.exe" -U postgres -h localhost -f "$Root\00_bootstrap.sql"
& "$PgBin\psql.exe" -U postgres -h localhost -f "$Root\01_test_db.sql"
foreach ($d in 'crm', 'crm_test') { & "$PgBin\psql.exe" -U postgres -h localhost -d $d -c 'CREATE EXTENSION IF NOT EXISTS pgcrypto; CREATE EXTENSION IF NOT EXISTS pg_trgm;' }
Write-Host 'Database ready.'
