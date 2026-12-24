$ErrorActionPreference = 'Stop'
git config core.hooksPath scripts/hooks
Write-Host "Configured git core.hooksPath -> scripts/hooks" -ForegroundColor Green
Write-Host "pre-commit hook will run .\gradlew.bat check before every commit."
