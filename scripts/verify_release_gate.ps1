param(
    [switch]$SkipPlaywright,
    [switch]$SkipR8Qa,
    [string]$HubRepo = "C:\projects\TCO-guests\kokoho-hub",
    [string]$AndroidRepo = "C:\projects\Kokoho"
)

$ErrorActionPreference = "Stop"
$sw = [System.Diagnostics.Stopwatch]::StartNew()

function Run-Step {
    param([string]$Title, [scriptblock]$Block)
    Write-Host "`n============================================================" -ForegroundColor Cyan
    Write-Host "STEP: $Title" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
    $stepSw = [System.Diagnostics.Stopwatch]::StartNew()
    & $Block
    if ($LASTEXITCODE -ne 0) {
        throw "Step failed ($LASTEXITCODE): $Title"
    }
    $stepSw.Stop()
    Write-Host ("PASS: {0} ({1:N1}s)" -f $Title, $stepSw.Elapsed.TotalSeconds) -ForegroundColor Green
}

$env:JAVA_HOME = 'C:\Program Files\Java\jdk-23'
$env:ANDROID_HOME = 'C:\Users\Kylec\AppData\Local\Android\Sdk'

Run-Step "1/6 Canonical Asset Byte-Identical Check" {
    & (Join-Path $AndroidRepo "scripts\sync_canonical_data.ps1") -CheckOnly -HubRepo $HubRepo -AndroidRepo $AndroidRepo
}

Run-Step "2/6 Rust Unfiltered Tests (kokoho-graph --release + kokoho-hub bin)" {
    Push-Location $HubRepo
    try {
        cargo test --release -p kokoho-graph
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        cargo test --bin kokoho-hub
    } finally {
        Pop-Location
    }
}

Run-Step "3/6 Cross-Language Node Golden Vector Tests" {
    Push-Location $HubRepo
    try {
        node tests/js/caution_policy.test.mjs
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        node tests/js/golden_vectors.test.mjs
    } finally {
        Pop-Location
    }
}

Run-Step "4/6 Android Unfiltered Unit Tests (fossDebug)" {
    Push-Location $AndroidRepo
    try {
        .\gradlew.bat :app:testFossDebugUnitTest "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon
    } finally {
        Pop-Location
    }
}

if (-not $SkipPlaywright) {
    Run-Step "5/6 Ephemeral Local Hub + Playwright /app & /dashboard E2E" {
        Push-Location $HubRepo
        try {
            cargo build --bin kokoho-hub
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
            node tests/e2e/local_hub_smoke.mjs
        } finally {
            Pop-Location
        }
    }
}

if (-not $SkipR8Qa) {
    Run-Step "6/6 Android R8-Minified Release-Parity Build (fossQa)" {
        Push-Location $AndroidRepo
        try {
            .\gradlew.bat :app:assembleFossQa "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon
        } finally {
            Pop-Location
        }
    }
}

$sw.Stop()
Write-Host ("`nALL HERMETIC RELEASE GATE CHECKS PASSED in {0:N1}s" -f $sw.Elapsed.TotalSeconds) -ForegroundColor Green
exit 0
