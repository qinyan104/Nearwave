$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
Push-Location (Join-Path $repoRoot "pc")
try {
    Write-Host "== Running Nearwave PC unit tests ==" -ForegroundColor Cyan
    go test ./...

    Write-Host "`n== Running clipboard hot-path benchmarks ==" -ForegroundColor Cyan
    go test -run=^$ -bench=. -benchmem ./internal/clipboard
} finally {
    Pop-Location
}
