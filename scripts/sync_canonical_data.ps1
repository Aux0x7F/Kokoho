param(
    [switch]$CheckOnly,
    [string]$HubRepo = "C:\projects\TCO-guests\kokoho-hub",
    [string]$AndroidRepo = "C:\projects\Kokoho"
)

$ErrorActionPreference = "Stop"

$canonicalDir = Join-Path $HubRepo "crates\kokoho-graph\data"
$hubStaticDir = Join-Path $HubRepo "static"
$androidAssetsDir = Join-Path $AndroidRepo "app\src\main\assets"

$catalogs = @(
    @{ Name = "kokoho_ontology.json"; CopyToHubStatic = $true },
    @{ Name = "kokoho_report_catalog.json"; CopyToHubStatic = $true },
    @{ Name = "kokoho_signatures.json"; CopyToHubStatic = $true },
    @{ Name = "kokoho_aviation_rules.json"; CopyToHubStatic = $true },
    @{ Name = "faa_rid_docs.json"; CopyToHubStatic = $false }
)

$drifted = @()

foreach ($item in $catalogs) {
    $src = Join-Path $canonicalDir $item.Name
    if (-not (Test-Path $src)) {
        throw "Missing canonical asset: $src"
    }
    $srcHash = (Get-FileHash -Algorithm SHA256 -Path $src).Hash
    $targets = @((Join-Path $androidAssetsDir $item.Name))
    if ($item.CopyToHubStatic) {
        $targets += (Join-Path $hubStaticDir $item.Name)
    }

    foreach ($dst in $targets) {
        $matches = (Test-Path $dst) -and ((Get-FileHash -Algorithm SHA256 -Path $dst).Hash -eq $srcHash)
        if (-not $matches) {
            if ($CheckOnly) {
                $drifted += "$($item.Name) -> $dst"
            } else {
                Copy-Item -Path $src -Destination $dst -Force
                Write-Host "SYNCED $($item.Name) -> $dst ($($srcHash.Substring(0, 12)))"
            }
        } else {
            Write-Host "OK     $($item.Name) == $dst ($($srcHash.Substring(0, 12)))"
        }
    }
}

if ($drifted.Count -gt 0) {
    Write-Error ("Canonical asset drift detected:`n - " + ($drifted -join "`n - "))
    exit 1
}
exit 0
