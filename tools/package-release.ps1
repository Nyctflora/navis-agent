[CmdletBinding()]
param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$BuildTools = '37.0.0',
    [string]$Store = $env:NAVIS_RELEASE_STORE,
    [string]$Alias = 'navis',
    [string]$Lineage = $env:NAVIS_SIGNING_LINEAGE,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$root = Split-Path $PSScriptRoot -Parent
$tools = Join-Path $Sdk "build-tools/$BuildTools"
$signer = Join-Path $tools 'apksigner.bat'
if (!$Store -or !$env:NAVIS_KEY_PASS) { throw 'Define NAVIS_RELEASE_STORE and NAVIS_KEY_PASS.' }

Push-Location $root
try {
    if (!$SkipBuild) {
        & .\gradlew.bat :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
        if ($LASTEXITCODE) { throw 'Gradle checks failed.' }
    }
    $build = 'app/build/outputs/apk/release'
    $item = (Get-Content "$build/output-metadata.json" -Raw | ConvertFrom-Json).elements[0]
    $version = $item.versionName
    $entry = (Get-Content 'app/src/main/assets/changelog.json' -Raw -Encoding utf8 | ConvertFrom-Json)[0]
    if ($entry.version -ne $version) { throw 'Add the current version to the changelog first.' }
    $dir = New-Item -ItemType Directory -Path "build/release/$version" -Force
    $name = "Navis-$version-arm64-v8a.apk"
    $apk = Join-Path $dir $name
    $options = @('--ks', $Store, '--ks-key-alias', $Alias, '--ks-pass', 'env:NAVIS_KEY_PASS',
        '--v1-signing-enabled', 'false', '--v2-signing-enabled', 'false',
        '--v3-signing-enabled', 'true', '--v4-signing-enabled', 'false')
    # 首次从内部版迁移时保留证书沿革；私钥文件始终位于仓库外。
    if ($Lineage) { $options += @('--lineage', $Lineage, '--rotation-min-sdk-version', '28') }
    & $signer sign @options --out $apk (Join-Path $build $item.outputFile)
    if ($LASTEXITCODE) { throw 'APK signing failed.' }
    & $signer verify --verbose --print-certs $apk
    if ($LASTEXITCODE) { throw 'APK verification failed.' }
    & "$tools/zipalign.exe" -c -P 16 4 $apk
    if ($LASTEXITCODE) { throw 'APK alignment failed.' }
    $sha = (Get-FileHash $apk -Algorithm SHA256).Hash.ToLowerInvariant()
    $manifest = [ordered]@{
        version = $version
        size = (Get-Item $apk).Length
        sha256 = $sha
        notes = $entry.changes -join "`n"
    }
    $manifest | ConvertTo-Json | Set-Content (Join-Path $dir 'update.json') -Encoding utf8NoBOM
    "$sha  $name" | Set-Content (Join-Path $dir 'SHA256SUMS') -Encoding ascii
    Write-Output $dir.FullName
} finally {
    Pop-Location
}
