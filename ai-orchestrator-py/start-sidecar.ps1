<#
.SYNOPSIS
    Start the ResumeLens Python AI Sidecar (FastAPI + PyMuPDF + scikit-learn + LangGraph).
.DESCRIPTION
    Clears stale HTTP/HTTPS proxy env vars, starts uvicorn on 127.0.0.1:8010 (configurable),
    and prints the exact Spring Boot properties needed to wire jd-rag-resume-backend to it.
#>
param(
    [string]$BindHost = "127.0.0.1",
    [int]$Port = 8010,
    [switch]$Reload
)

$ErrorActionPreference = "Stop"
$RepoDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Uvicorn = Join-Path $RepoDir ".venv\Scripts\uvicorn.exe"

if (-not (Test-Path $Uvicorn)) {
    throw "Virtual environment not found at $Uvicorn. Run 'python -m venv .venv' and '.\.venv\Scripts\pip.exe install -e .[dev]' first."
}

# Avoid stale local proxy env vars interfering with localhost or outbound LLM calls
$env:HTTP_PROXY = $null
$env:HTTPS_PROXY = $null
$env:ALL_PROXY = $null
$env:NO_PROXY = "*"

Write-Host "Starting ResumeLens Python AI Sidecar at http://${BindHost}:${Port} ..." -ForegroundColor Cyan
Write-Host "To connect Spring Boot (jd-rag-resume-backend), start it with:" -ForegroundColor Green
Write-Host "  PYTHON_SIDECAR_ENABLED=true" -ForegroundColor Yellow
Write-Host "  PYTHON_SIDECAR_BASE_URL=http://${BindHost}:${Port}" -ForegroundColor Yellow
Write-Host ""

Set-Location $RepoDir
$argsList = @("resumelens_orchestrator.app:app", "--host", $BindHost, "--port", "$Port")
if ($Reload) {
    $argsList += "--reload"
}
& $Uvicorn @argsList
