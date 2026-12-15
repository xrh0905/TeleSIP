#requires -Version 7.3
[CmdletBinding()]
param([switch] $VerifyOnly)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }
if (!$sdk) { throw 'The Windows runner does not provide the Android SDK.' }
$sdk = (Resolve-Path -LiteralPath $sdk).Path
$manager = Join-Path $sdk 'cmdline-tools/latest/bin/sdkmanager.bat'
if (!(Test-Path -LiteralPath $manager)) { $manager = (Get-Command sdkmanager.bat).Source }

$packages = @('build-tools;36.0.0', 'ndk;30.0.16248370')
if (!$VerifyOnly) {
    $packages += 'platform-tools', 'platforms;android-37.0', 'platforms;android-37.2', 'cmake;3.31.6'
}
$missing = @($packages | Where-Object {
    !(Test-Path -LiteralPath (Join-Path $sdk "$($_.Replace(';', '/'))/package.xml"))
})
if ($missing.Count) {
    & $manager "--sdk_root=$sdk" --install @missing
}
foreach ($package in $packages) {
    $metadata = Join-Path $sdk "$($package.Replace(';', '/'))/package.xml"
    if (!(Test-Path -LiteralPath $metadata)) { throw "Missing SDK component $package" }
}
"ANDROID_HOME=$sdk", "ANDROID_SDK_ROOT=$sdk" | Add-Content -LiteralPath $env:GITHUB_ENV -Encoding utf8
