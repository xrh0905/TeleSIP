#requires -Version 7.3
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if ($env:RELEASE_TAG -cnotmatch '^v[A-Za-z0-9][A-Za-z0-9.+_-]*$' -or
    $env:RELEASE_TAG.Contains('..') -or $env:RELEASE_TAG -match '\.$|\.lock$') {
    throw 'Expected a v* release tag such as v0.1.0 or v0.2.0-rc1.'
}

# Only read the explicit artifact names emitted by package.ps1.
$hashes = @(Get-Content -LiteralPath 'dist/SHA256SUMS')
foreach ($file in 'TeleSIP-debug.apk', 'TeleSIP-test.apk', 'TeleSIP-release-unsigned.apk') {
    $sha = (Get-FileHash -LiteralPath "dist/$file" -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($hashes.Count -ne 3 -or "$sha  $file" -cnotin $hashes) {
        throw "Downloaded checksum mismatch for $file"
    }
}

foreach ($key in 'ANDROID_KEYSTORE_BASE64','ANDROID_KEYSTORE_PASSWORD','ANDROID_KEY_ALIAS','ANDROID_KEY_PASSWORD') {
    if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($key))) {
        throw 'Missing release signing secrets. Refusing to publish a temporary signature.'
    }
}
$expected = (Get-Content -Raw -LiteralPath "$PSScriptRoot/release-certificate.sha256").Trim()
if ($expected -cnotmatch '^[0-9a-f]{64}$') { throw 'Invalid release certificate fingerprint.' }

$out = (New-Item -ItemType Directory -Path 'release').FullName
$apk = Join-Path $out 'TeleSIP.apk'
$store = Join-Path $env:RUNNER_TEMP "telesip-$([guid]::NewGuid()).keystore"
$signer = Join-Path $env:ANDROID_HOME 'build-tools/36.0.0/lib/apksigner.jar'
try {
    [IO.File]::WriteAllBytes($store, [Convert]::FromBase64String($env:ANDROID_KEYSTORE_BASE64))
    $env:ANDROID_KEYSTORE_BASE64 = $null
    $options = @(
        '-jar', $signer, 'sign', '--ks', $store, '--ks-key-alias', $env:ANDROID_KEY_ALIAS,
        '--ks-pass', 'env:ANDROID_KEYSTORE_PASSWORD', '--key-pass', 'env:ANDROID_KEY_PASSWORD',
        '--v4-signing-enabled', 'false', '--out', $apk, 'dist/TeleSIP-release-unsigned.apk'
    )
    & java.exe @options *> $null
    if ($LASTEXITCODE -ne 0) { throw 'Signing tool failed.' }
} catch {
    throw 'Release signing failed. Check the keystore, alias and passwords.'
} finally {
    $env:ANDROID_KEYSTORE_PASSWORD = $null
    $env:ANDROID_KEY_PASSWORD = $null
    $env:ANDROID_KEYSTORE_BASE64 = $null
    if (Test-Path -LiteralPath $store) { Remove-Item -LiteralPath $store }
}
$signatures = & java.exe -jar $signer verify --print-certs $apk
$digests = @($signatures | Where-Object { $_ -match '^Signer #\d+ certificate SHA-256 digest:' })
if ($digests.Count -ne 1 -or $digests[0] -notmatch "^Signer #1 certificate SHA-256 digest: $expected$") {
    throw 'The APK signature does not match the expected release certificate.'
}
Write-Host "Verified Android signing certificate SHA-256 $expected"
$digest = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
"$digest  $(Split-Path -Leaf $apk)" | Set-Content -LiteralPath "$out/SHA256SUMS" -Encoding ascii
