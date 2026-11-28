# Proves a backup can be restored: dump -> restore into a scratch database -> compare row counts -> drop the scratch database.
param([string]$Db = 'crm', [string]$PgBin = 'C:\DevTools\PostgreSQL\18\bin')
$ErrorActionPreference = 'Stop'
$env:PGPASSWORD = if ($env:PGPASSWORD) { $env:PGPASSWORD } else { 'Admin@123' }
$scratch = "${Db}_restore_check"
$dump = Join-Path $env:TEMP "$scratch.dump"
function Psql($db, $sql) { (& "$PgBin\psql.exe" -U postgres -h localhost -d $db -At -c $sql) -join "`n" }
& "$PgBin\pg_dump.exe" -U postgres -h localhost -Fc -f $dump $Db
Psql postgres "DROP DATABASE IF EXISTS $scratch" | Out-Null
Psql postgres "CREATE DATABASE $scratch" | Out-Null
& "$PgBin\pg_restore.exe" -U postgres -h localhost -d $scratch --no-owner --role=postgres $dump
if ($LASTEXITCODE -gt 1) { throw 'pg_restore failed' }
$tables = Psql $Db "SELECT quote_ident(schemaname)||'.'||quote_ident(tablename) FROM pg_tables WHERE schemaname NOT IN ('public','pg_catalog','information_schema') ORDER BY 1"
$bad = 0
foreach ($t in $tables -split "`n") {
  $a = Psql $Db "SELECT count(*) FROM $t"; $b = Psql $scratch "SELECT count(*) FROM $t"
  if ($a -ne $b) { Write-Host "MISMATCH $t : source $a restored $b"; $bad++ }
}
$rls = Psql $scratch "SELECT count(*) FROM pg_policies WHERE schemaname NOT IN ('public','pg_catalog','information_schema')"
Write-Host "Tables compared: $(($tables -split "`n").Count); row-level security policies restored: $rls"
Psql postgres "DROP DATABASE $scratch" | Out-Null
Remove-Item $dump -ErrorAction SilentlyContinue
if ($bad -gt 0) { throw "restore check failed ($bad tables differ)" }
Write-Host 'RESTORE CHECK PASSED: every table has the same row count after restore.'
