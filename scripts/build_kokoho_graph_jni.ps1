# Builds crates/kokoho-graph with JNI bindings (--features jni --release) across
# Android ABIs (arm64-v8a, armeabi-v7a, x86_64) and Windows host JVM tests (x86_64-pc-windows-msvc).

[CmdletBinding()]
param(
    [string]$CrateManifestPath = 'C:\projects\TCO-guests\kokoho-hub\crates\kokoho-graph\Cargo.toml',
    [string]$OutJniLibsDir = 'C:\projects\Kokoho\app\src\main\jniLibs',
    [string]$OutHostDllDir = 'C:\projects\Kokoho\app\build\host-jni',
    [string]$NdkVersion = '27.2.12479018',
    [int]$AndroidApiLevel = 26
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $CrateManifestPath)) {
    throw "Crate manifest not found at: $CrateManifestPath"
}
$CrateManifestPath = (Resolve-Path -LiteralPath $CrateManifestPath).Path

$ndkCandidates = @(
    "C:\Users\Kylec\AppData\Local\Android\Sdk\ndk\$NdkVersion"
)
if ($env:LOCALAPPDATA) {
    $ndkCandidates += (Join-Path $env:LOCALAPPDATA "Android\Sdk\ndk\$NdkVersion")
}
if ($env:ANDROID_SDK_ROOT) {
    $ndkCandidates += (Join-Path $env:ANDROID_SDK_ROOT "ndk\$NdkVersion")
}
if ($env:ANDROID_HOME) {
    $ndkCandidates += (Join-Path $env:ANDROID_HOME "ndk\$NdkVersion")
}
if ($env:ANDROID_NDK_HOME) {
    $ndkCandidates += $env:ANDROID_NDK_HOME
}
if ($env:ANDROID_NDK_ROOT) {
    $ndkCandidates += $env:ANDROID_NDK_ROOT
}

$ndkDir = $null
foreach ($candidate in $ndkCandidates) {
    if ($candidate -and (Test-Path -LiteralPath $candidate)) {
        $ndkDir = (Resolve-Path -LiteralPath $candidate).Path
        break
    }
}
if (-not $ndkDir) {
    throw "Android NDK $NdkVersion not found. Checked: $($ndkCandidates -join ', ')"
}

$ndkBin = Join-Path $ndkDir 'toolchains\llvm\prebuilt\windows-x86_64\bin'
$aarch64Linker = Join-Path $ndkBin "aarch64-linux-android${AndroidApiLevel}-clang.cmd"
$armv7Linker   = Join-Path $ndkBin "armv7a-linux-androideabi${AndroidApiLevel}-clang.cmd"
$x86_64Linker  = Join-Path $ndkBin "x86_64-linux-android${AndroidApiLevel}-clang.cmd"
$llvmAr        = Join-Path $ndkBin 'llvm-ar.exe'

foreach ($toolPath in @($aarch64Linker, $armv7Linker, $x86_64Linker, $llvmAr)) {
    if (-not (Test-Path -LiteralPath $toolPath)) {
        throw "Required NDK toolchain binary missing: $toolPath"
    }
}

$requiredTargets = @(
    'aarch64-linux-android',
    'armv7-linux-androideabi',
    'x86_64-linux-android',
    'x86_64-pc-windows-msvc'
)
$installedTargets = @(& rustup target list --installed)
if ($LASTEXITCODE -ne 0) {
    throw "rustup target list --installed failed with exit code $LASTEXITCODE"
}
$missingTargets = @($requiredTargets | Where-Object { $installedTargets -notcontains $_ })
if ($missingTargets.Count -gt 0) {
    Write-Host "Installing missing Rust targets: $($missingTargets -join ', ')"
    & rustup target add @missingTargets
    if ($LASTEXITCODE -ne 0) {
        throw "rustup target add failed with exit code $LASTEXITCODE"
    }
}

$metadataJson = & cargo metadata --manifest-path $CrateManifestPath --no-deps --format-version 1
if ($LASTEXITCODE -ne 0) {
    throw "cargo metadata failed for $CrateManifestPath with exit code $LASTEXITCODE"
}
$metadata = $metadataJson | ConvertFrom-Json
$cargoTargetDir = $metadata.target_directory
if (-not $cargoTargetDir) {
    throw "Unable to determine Cargo target_directory from cargo metadata"
}

$aarch64RustFlags = if ($env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS) {
    "$($env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS) -C link-arg=-Wl,-z,max-page-size=16384"
} else {
    '-C link-arg=-Wl,-z,max-page-size=16384'
}
$x86_64RustFlags = if ($env:CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS) {
    "$($env:CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS) -C link-arg=-Wl,-z,max-page-size=16384"
} else {
    '-C link-arg=-Wl,-z,max-page-size=16384'
}

$envOverrides = @{
    'CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER'   = $aarch64Linker
    'CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER' = $armv7Linker
    'CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER'    = $x86_64Linker
    'CARGO_TARGET_AARCH64_LINUX_ANDROID_AR'       = $llvmAr
    'CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_AR'     = $llvmAr
    'CARGO_TARGET_X86_64_LINUX_ANDROID_AR'        = $llvmAr
    'AR_aarch64_linux_android'                    = $llvmAr
    'AR_armv7_linux_androideabi'                  = $llvmAr
    'AR_x86_64_linux_android'                     = $llvmAr
    'CC_aarch64_linux_android'                    = $aarch64Linker
    'CC_armv7_linux_androideabi'                  = $armv7Linker
    'CC_x86_64_linux_android'                     = $x86_64Linker
    'CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS' = $aarch64RustFlags
    'CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS'  = $x86_64RustFlags
}

$savedEnv = @{}
foreach ($key in $envOverrides.Keys) {
    $savedEnv[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
}

try {
    foreach ($entry in $envOverrides.GetEnumerator()) {
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }

    $androidBuilds = @(
        @{ Triple = 'aarch64-linux-android';   Abi = 'arm64-v8a' },
        @{ Triple = 'armv7-linux-androideabi'; Abi = 'armeabi-v7a' },
        @{ Triple = 'x86_64-linux-android';    Abi = 'x86_64' }
    )

    foreach ($item in $androidBuilds) {
        $triple = $item.Triple
        $abi = $item.Abi
        Write-Host "[kokoho-graph-jni] Building $triple ($abi) with --features jni --release ..."
        & cargo build --manifest-path $CrateManifestPath --features jni --release --target $triple
        if ($LASTEXITCODE -ne 0) {
            throw "cargo build failed for target $triple with exit code $LASTEXITCODE"
        }

        $builtSo = Join-Path $cargoTargetDir "$triple\release\libkokoho_graph.so"
        if (-not (Test-Path -LiteralPath $builtSo)) {
            throw "Expected shared library not found at: $builtSo"
        }

        $destAbiDir = Join-Path $OutJniLibsDir $abi
        New-Item -ItemType Directory -Force -Path $destAbiDir | Out-Null
        $destSo = Join-Path $destAbiDir 'libkokoho_graph.so'
        Copy-Item -LiteralPath $builtSo -Destination $destSo -Force
        $sizeKb = [Math]::Round(((Get-Item -LiteralPath $destSo).Length / 1KB), 1)
        Write-Host "[kokoho-graph-jni] Staged $destSo (${sizeKb} KB)"
    }

    $hostTriple = 'x86_64-pc-windows-msvc'
    Write-Host "[kokoho-graph-jni] Building $hostTriple (host JVM DLL) with --features jni --release ..."
    & cargo build --manifest-path $CrateManifestPath --features jni --release --target $hostTriple
    if ($LASTEXITCODE -ne 0) {
        throw "cargo build failed for target $hostTriple with exit code $LASTEXITCODE"
    }

    $builtDll = Join-Path $cargoTargetDir "$hostTriple\release\kokoho_graph.dll"
    if (-not (Test-Path -LiteralPath $builtDll)) {
        throw "Expected host DLL not found at: $builtDll"
    }

    New-Item -ItemType Directory -Force -Path $OutHostDllDir | Out-Null
    $destDll = Join-Path $OutHostDllDir 'kokoho_graph.dll'
    Copy-Item -LiteralPath $builtDll -Destination $destDll -Force
    $dllSizeKb = [Math]::Round(((Get-Item -LiteralPath $destDll).Length / 1KB), 1)
    Write-Host "[kokoho-graph-jni] Staged $destDll (${dllSizeKb} KB)"
}
finally {
    foreach ($key in $savedEnv.Keys) {
        [Environment]::SetEnvironmentVariable($key, $savedEnv[$key], 'Process')
    }
}
