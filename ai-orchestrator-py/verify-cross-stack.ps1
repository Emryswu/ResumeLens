<#
.SYNOPSIS
    One-click cross-process verification: boots real Python uvicorn sidecar, runs Java E2E
    integration test against it (PyMuPDF two-column PDF + scikit-learn rerank + LangGraph),
    then cleanly shuts down the uvicorn process.
#>
param(
    [int]$Port = 18010
)

$ErrorActionPreference = "Stop"
$PyDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RootDir = Split-Path -Parent $PyDir
$JavaDir = Join-Path $RootDir "jd-rag-resume-backend"
$Uvicorn = Join-Path $PyDir ".venv\Scripts\uvicorn.exe"

if (-not (Test-Path $Uvicorn)) {
    throw "Python sidecar venv missing: $Uvicorn"
}

$env:HTTP_PROXY = $null
$env:HTTPS_PROXY = $null
$env:ALL_PROXY = $null
$env:NO_PROXY = "*"

$proc = Start-Process -FilePath $Uvicorn `
    -ArgumentList "resumelens_orchestrator.app:app", "--host", "127.0.0.1", "--port", "$Port" `
    -WorkingDirectory $PyDir `
    -PassThru `
    -WindowStyle Hidden

$exitCode = 1
try {
    $healthUrl = "http://127.0.0.1:${Port}/health"
    $ready = $false
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 400
        try {
            $resp = Invoke-RestMethod -Uri $healthUrl -TimeoutSec 2
            if ($resp.status -eq "ok") {
                Write-Host "[OK] Python sidecar healthy at $healthUrl (PID=$($proc.Id))" -ForegroundColor Green
                $ready = $true
                break
            }
        } catch {}
    }
    if (-not $ready) {
        throw "Python sidecar did not become healthy at $healthUrl"
    }

    Push-Location $JavaDir
    try {
        & ".\mvnw.cmd" -B --no-transfer-progress test `
            "-Dtest=PythonSidecarIntegrationTests" `
            "-Dpython.sidecar.e2e.url=http://127.0.0.1:${Port}"
        $exitCode = $LASTEXITCODE
    } finally {
        Pop-Location
    }
} finally {
    if ($proc -and -not $proc.HasExited) {
        Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
        Write-Host "[CLEANUP] Stopped Python sidecar PID=$($proc.Id)" -ForegroundColor Cyan
    }
}

exit $exitCode
