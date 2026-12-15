#requires -Version 7.3
[CmdletBinding()]
param(
    [string]$Sdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }),
    [switch]$Mirror,
    [switch]$Offline,
    [switch]$TestApk,
    [switch]$LowMemory
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (!$Sdk) { throw 'Pass the Android SDK root with -Sdk or set ANDROID_HOME.' }
$env:ANDROID_HOME = (Resolve-Path -LiteralPath $Sdk).Path
Push-Location $PSScriptRoot
try {
    $gradle = './gradlew.bat'
    $options = @('--console=plain')
    if ($LowMemory) {
        $options += @('--no-daemon', '--max-workers=2', '-Pkotlin.compiler.execution.strategy=in-process',
            '-Dorg.gradle.jvmargs=-Xmx1664m -Dfile.encoding=UTF-8')
    }
    if ($Mirror) {
        $options += '-Pmirror=cn'
        # Use the same checksum as the wrapper, including when reusing the archive.
        $version = '9.9.3'
        $base = Join-Path $PSScriptRoot 'build/gradle-mirror'
        $zip = Join-Path $base "gradle-$version-bin.zip"
        $sum = ((Get-Content gradle/wrapper/gradle-wrapper.properties |
            Where-Object { $_.StartsWith('distributionSha256Sum=') }) -split '=')[1]
        New-Item -ItemType Directory -Force -Path $base | Out-Null
        if (!(Test-Path -LiteralPath $zip) -and !$Offline) {
            & curl.exe --fail --location --retry 3 "https://repo.huaweicloud.com/gradle/gradle-$version-bin.zip" -o "$zip.part"
            if ((Get-FileHash -LiteralPath "$zip.part").Hash -ne $sum) { throw 'Gradle checksum mismatch.' }
            Move-Item -LiteralPath "$zip.part" -Destination $zip -Force
        }
        if ((Get-FileHash -LiteralPath $zip).Hash -ne $sum) { throw 'Gradle checksum mismatch.' }
        $gradle = "$base/gradle-$version/bin/gradle.bat"
        if (!(Test-Path -LiteralPath $gradle)) { & tar.exe -xf $zip -C $base }
    }
    if ($Offline) { $options += '--offline' }
    & $gradle @options :core:test :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
    $out = (New-Item -ItemType Directory -Path dist -Force).FullName
    $directory = 'app/build/outputs/apk'
    $test = "$out/TeleSIP-debug.apk"
    $release = "$out/TeleSIP-release-unsigned.apk"
    Copy-Item -LiteralPath "$directory/debug/app-debug.apk" -Destination $test
    Copy-Item -LiteralPath "$directory/release/app-release-unsigned.apk" -Destination $release
    & ./native/verify-apk.ps1 -Sdk $env:ANDROID_HOME -Apk $test
    & ./native/verify-apk.ps1 -Sdk $env:ANDROID_HOME -Apk $release -Unsigned
    $outputs = @($test, $release)
    if ($TestApk) {
        # This is the local Windows developer's standard debug key. Never use a publishing key here.
        $homeDir = if ($env:ANDROID_USER_HOME) { $env:ANDROID_USER_HOME } else { "$HOME/.android" }
        $devKey = Join-Path $homeDir 'debug.keystore'
        $candidate = "$out/TeleSIP-test.apk"
        & "$env:ANDROID_HOME/build-tools/36.0.0/apksigner.bat" sign --ks $devKey --ks-key-alias androiddebugkey `
            --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false --out $candidate $release
        & ./native/verify-apk.ps1 -Sdk $env:ANDROID_HOME -Apk $candidate
        $outputs += $candidate
    }
    $sums = foreach ($apk in $outputs) {
        $hash = Get-FileHash -LiteralPath $apk
        "$($hash.Hash.ToLowerInvariant())  $(Split-Path $apk -Leaf)"
    }
    $sums | Set-Content -LiteralPath "$out/SHA256SUMS" -Encoding ascii
    $sums
} finally {
    Pop-Location
}
