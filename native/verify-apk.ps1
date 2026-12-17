#requires -Version 7.3
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $Apk,
    [string] $Sdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }),
    [switch] $Unsigned
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Set-StrictMode -Version Latest
if (!$Sdk) { throw 'Set ANDROID_HOME or pass -Sdk.' }
$apkPath = (Resolve-Path -LiteralPath $Apk).Path
$tools = (Resolve-Path "$Sdk/build-tools/36.0.0").Path
$llvm = (Resolve-Path "$Sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/windows-x86_64/bin").Path
$architectures = @{ 'arm64-v8a' = 'AArch64'; 'x86_64' = 'Advanced Micro Devices X86-64' }
$work = "$PSScriptRoot/../build/native/verify"
New-Item -ItemType Directory -Path $work -Force | Out-Null

function Test-Library([IO.Compression.ZipArchiveEntry] $Entry) {
    $name = $Entry.FullName
    $abi = $name.Split('/')[1]
    if (!$architectures.ContainsKey($abi)) { throw "Unexpected ABI in $name" }
    # Never extract a path supplied by the archive.
    $temp = "$work/$([guid]::NewGuid()).so"
    try {
        [IO.Compression.ZipFileExtensions]::ExtractToFile($Entry, $temp)
        $elf = & "$llvm/llvm-readelf.exe" -h -lW $temp
        $machine = $architectures[$abi]
        if (!($elf -match "Machine:\s+$machine\s*$")) { throw "Wrong architecture for $name" }
        $loads = @($elf -match '^\s*LOAD\s')
        if (!$loads.Count) { throw "No ELF LOAD segments in $name" }
        foreach ($line in $loads) {
            $fields = $line.Trim() -split '\s+'
            $offset = [Convert]::ToUInt64($fields[1], 16)
            $address = [Convert]::ToUInt64($fields[2], 16)
            $alignment = [Convert]::ToUInt64($fields[-1], 16)
            if ($alignment -lt 16384 -or ($offset % 16384) -ne ($address % 16384)) {
                throw "Invalid 16 KiB ELF layout for $name ($line)"
            }
        }
        if ($Entry.Name -ceq 'libtelesip.so') {
            $symbols = & "$llvm/llvm-nm.exe" -D --defined-only $temp
            foreach ($method in 'start','command','nativeSetSurface') {
                $symbol = "Java_io_github_xrh0905_telesip_engine_NativeSip_$method"
                if (!($symbols -match "\s$symbol$")) { throw "$name missing JNI method $method" }
            }
        }
        Write-Host "Checked $name ($($loads.Count) ELF LOAD segments)"
    } finally {
        if (Test-Path -LiteralPath $temp) { Remove-Item -LiteralPath $temp }
    }
}

$badging = & "$tools/aapt2.exe" dump badging $apkPath
if (!($badging -cmatch "^package: name='io\.github\.xrh0905\.telesip' ") -or
    !($badging -cmatch "^(minSdkVersion|sdkVersion):'34'") -or
    !($badging -cmatch "^targetSdkVersion:'37'")) {
    throw 'Expected TeleSIP, minSdk 34 and targetSdk 37.'
}
& "$tools/zipalign.exe" -P 16 -c 4 $apkPath
if ($Unsigned) {
    Write-Warning 'Signature check omitted for a pre-signing build.'
} else {
    & "$tools/apksigner.bat" verify $apkPath
}

$archive = [IO.Compression.ZipFile]::OpenRead($apkPath)
try {
    foreach ($file in Get-ChildItem "$PSScriptRoot/assets/licenses" -Filter '*.txt' -File) {
        $entry = $archive.GetEntry("assets/licenses/$($file.Name)")
        if (!$entry) { throw "Missing notice: $($file.Name)" }
        $stream = $entry.Open()
        try {
            if ((Get-FileHash -InputStream $stream).Hash -ne (Get-FileHash $file.FullName).Hash) {
                throw "Stale notice: $($file.Name)"
            }
        } finally {
            $stream.Dispose()
        }
    }
    $libraries = @($archive.Entries | Where-Object { $_.FullName -clike 'lib/*.so' })
    foreach ($lib in $libraries) { Test-Library $lib }
    foreach ($abi in $architectures.Keys) {
        if (@($libraries | Where-Object { $_.FullName -ceq "lib/$abi/libtelesip.so" }).Count -ne 1) {
            throw "Expected exactly one libtelesip.so for $abi."
        }
    }
} finally {
    $archive.Dispose()
}

Write-Host 'Checked TeleSIP package, SDK levels, ZIP alignment, ELF objects, JNI exports and native notices.'
Get-FileHash -LiteralPath $apkPath
