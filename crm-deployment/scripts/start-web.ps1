# Starts the React dev server on http://localhost:5173 (proxies /api to the backend).
$web = Resolve-Path "$PSScriptRoot\..\..\CRM-Ji-React-App"
if (-not (Test-Path "$web\node_modules")) { Push-Location $web; npm install; Pop-Location }
Start-Process -FilePath node -ArgumentList 'node_modules\vite\bin\vite.js' -WorkingDirectory $web -WindowStyle Hidden
Write-Host 'Web app: http://localhost:5173'
