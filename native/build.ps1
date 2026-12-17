#requires -Version 7.3
[CmdletBinding()]
param(
    [string] $Sdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }),
    [ValidateSet('arm64-v8a', 'x86_64')] [string[]] $Abi = @('x86_64', 'arm64-v8a'),
    [ValidateRange(1, 64)] [int] $Jobs = [Math]::Min([Environment]::ProcessorCount, 8),
    [switch] $Offline
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Set-StrictMode -Version Latest
if (!$IsWindows) { throw 'This bootstrap uses Git for Windows. See native/README.md.' }
if (!$Sdk) { throw 'Set ANDROID_HOME or pass -Sdk.' }
$root = (Resolve-Path "$PSScriptRoot/..").Path.Replace('\','/')
$work = "$root/build/native"
$cache = "$work/cache"
$ndk = (Resolve-Path "$Sdk/ndk/30.0.16248370").Path.Replace('\','/')
$llvm = "$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin"
$cmakeBin = (Resolve-Path "$Sdk/cmake/3.31.6/bin").Path.Replace('\','/')
$gitRoot = Split-Path -Parent (Split-Path -Parent (Get-Command git.exe).Source)
$bash = (Resolve-Path "$gitRoot/bin/bash.exe").Path
$sourceLock = Get-Content "$PSScriptRoot/sources.json" -Raw | ConvertFrom-Json -AsHashtable
$patchRoot = "$root/engine-baresip/src/main/cpp/patches"
$modules = 'aaudio;auconv;auresamp;dtls_srtp;g711;libg722;opus;ice;stun;turn;srtp;mwi;avcodec;vp8'
$env:SOURCE_DATE_EPOCH = '1767225600'

function Get-ContentKey([string[]] $Parts) {
    $bytes = [Text.Encoding]::UTF8.GetBytes($Parts -join '|')
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).Substring(0, 16)
}

function Get-Archive($Entry) {
    $path = "$cache/$($Entry.archive)"
    if (Test-Path -LiteralPath $path) {
        if ((Get-FileHash -LiteralPath $path).Hash -eq $Entry.sha256) { return $path }
        throw "Corrupt cache file. Remove $path and retry."
    }
    if ($Offline) { throw "Offline cache miss: $path" }
    foreach ($url in $Entry.urls) {
        Write-Host "Downloading $url"
        try {
            curl.exe --proto '=https' --proto-redir '=https' -fsSL --retry 2 --connect-timeout 15 --max-time 300 --output "$path.part" $url
            if ((Get-FileHash -LiteralPath "$path.part").Hash -ne $Entry.sha256) {
                throw "SHA-256 mismatch for $url"
            }
            Move-Item -LiteralPath "$path.part" -Destination $path
            return $path
        } catch {
            Write-Warning $_.Exception.Message
        }
    }
    throw "No verified archive for $($Entry.archive)"
}

function Expand-Sources {
    foreach ($name in $sourceLock.Keys) {
        $entry = $sourceLock[$name]
        $archive = Get-Archive $entry
        $patches = @()
        if (Test-Path -LiteralPath "$patchRoot/$name") {
            $patches = @(Get-ChildItem "$patchRoot/$name" -Filter '*.patch' -File | Sort-Object Name)
        }
        $key = Get-ContentKey (@($entry.sha256) + @($patches | Get-FileHash | ForEach-Object Hash))
        $relative = "build/native/src/$name-$key"
        $dest = "$root/$relative"
        $sources[$name] = $dest
        if (Test-Path -LiteralPath "$dest/.ready") { continue }
        Write-Host "Preparing $name"
        New-Item -ItemType Directory -Path $dest -Force | Out-Null
        switch ($name) {
            'make' { tar.exe -xf $archive -C $dest usr/bin/make.exe }
            'perl' { tar.exe -xf $archive -C $dest usr/share/perl5/core_perl }
            default { tar.exe -xf $archive -C $dest --strip-components=1 }
        }
        foreach ($patch in $patches) {
            git.exe -C $root apply --whitespace=nowarn --ignore-space-change "--directory=$relative" $patch.FullName
        }
        New-Item -ItemType File -Path "$dest/.ready" | Out-Null
    }
}

function Build-Video([string] $Name, [string[]] $Required) {
    $script = "$PSScriptRoot/build-video.sh"
    $stamp = "$prefix/$Name.key"
    $inputs = @($sources[$Name], $ndk, $arch, $prefix, (Get-FileHash $script).Hash)
    if ($Name -eq 'ffmpeg') {
        if (!(Test-Path "$prefix/lib/libx264.a") -or !(Test-Path "$prefix/libx264.key")) {
            throw 'FFmpeg requires libx264; build libx264 first.'
        }
        $inputs += Get-Content "$prefix/libx264.key"
    }
    $key = Get-ContentKey $inputs
    if ((Test-Path $stamp) -and (Get-Content $stamp) -eq $key -and
        !($Required | Where-Object { !(Test-Path "$prefix/$_") })) {
        Write-Host "$Name $arch is cached."
        return
    }
    if (Test-Path -LiteralPath $stamp) { Remove-Item -LiteralPath $stamp }
    Write-Host "Building $Name for $arch"
    $obj = "$work/obj/$arch/$Name-$key"
    New-Item -ItemType Directory -Path $obj, "$prefix/lib", "$prefix/include" -Force | Out-Null
    Push-Location $obj
    try {
        $src = [IO.Path]::GetRelativePath($PWD.Path, $sources[$Name]).Replace('\','/')
        & $bash --noprofile --norc $script $ndk $sources.make $arch $Name $src $prefix $root $Jobs
        foreach ($file in $Required) {
            if (!(Test-Path "$prefix/$file")) { throw "$Name did not install $file" }
        }
        if ($Name -eq 'ffmpeg') {
            $syms = & "$llvm/llvm-nm.exe" -g --defined-only "$prefix/lib/libavcodec.a"
            foreach ($symbol in 'ff_h264_decoder', 'ff_libx264_encoder') {
                if (!($syms -match "\s$symbol$")) { throw "libavcodec.a is missing $symbol" }
            }
        }
        Set-Content -Path $stamp -Value $key
        Write-Host "Built $Name for $arch"
    } finally {
        Pop-Location
    }
}

function Build-OpenSsl {
    $inc = "$prefix/include/openssl"
    $obj = "$work/obj/$arch/openssl"
    $script = "$PSScriptRoot/build-openssl.sh"
    $key = Get-ContentKey @($sources.openssl, $sources.make, $sources.perl, $ndk, $arch, (Get-FileHash $script).Hash)
    $stamp = "$prefix/openssl.key"
    if ((Test-Path "$inc/configuration.h") -and (Test-Path "$prefix/lib/libcrypto.a") -and
        (Test-Path "$prefix/lib/libssl.a") -and (Test-Path $stamp) -and (Get-Content $stamp) -eq $key) {
        Write-Host "OpenSSL $arch is cached."
        return
    }
    Write-Host "Building OpenSSL for $arch"
    New-Item -ItemType Directory -Path "$obj-$key", $inc, "$prefix/lib" -Force | Out-Null
    Push-Location "$obj-$key"
    try {
        $src = [IO.Path]::GetRelativePath($PWD.Path, $sources.openssl).Replace('\','/')
        & $bash --noprofile --norc $script $ndk $sources.make $sources.perl $arch $src $Jobs
        Copy-Item "$src/include/openssl/*.h", 'include/openssl/*.h' -Destination $inc -Force
        Copy-Item 'libssl.a', 'libcrypto.a' -Destination "$prefix/lib" -Force
        Set-Content -Path $stamp -Value $key
    } finally {
        Pop-Location
    }
}

function Build-CMakeLibrary([string] $Name, [string] $Target, [string[]] $Options) {
    $obj = "$work/obj/$arch/$Name"
    $common = @(
        '-G', 'Ninja', "-DCMAKE_MAKE_PROGRAM=$cmakeBin/ninja.exe",
        "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake",
        "-DANDROID_ABI=$arch", '-DANDROID_PLATFORM=android-34',
        '-DCMAKE_BUILD_TYPE=Release', '-DCMAKE_POSITION_INDEPENDENT_CODE=ON',
        '-DCMAKE_C_VISIBILITY_PRESET=hidden', "-DCMAKE_INSTALL_PREFIX=$prefix",
        "-DCMAKE_C_FLAGS=-g0 -ffile-prefix-map=$root=. -ffile-prefix-map=$ndk=/ndk"
    )
    if ($Name -in 're', 'baresip') {
        $common += @(
            '-DUSE_OPENSSL=ON', "-DOPENSSL_INCLUDE_DIR=$prefix/include",
            "-DOPENSSL_SSL_LIBRARY=$prefix/lib/libssl.a",
            "-DOPENSSL_CRYPTO_LIBRARY=$prefix/lib/libcrypto.a"
        )
    }
    # An upstream rollback can install headers older than the existing object
    # files. Invalidate dependents by source identity, not just by timestamp.
    $inputs = @($sources[$Name], $cmakeBin)
    if ($Name -in 're', 'baresip') { $inputs += Get-Content "$prefix/openssl.key" }
    if ($Name -eq 'baresip') {
        $inputs += $sources.re, $sources.opus, $sources.libg722,
            $sources.ffmpeg, $sources.libx264, $sources.libvpx,
            (Get-Content "$prefix/libx264.key"), (Get-Content "$prefix/libvpx.key"),
            (Get-Content "$prefix/ffmpeg.key")
    }
    if ($Name -eq 'libg722') { $inputs += (Get-FileHash "$PSScriptRoot/libg722.cmake").Hash }
    $configuration = Get-ContentKey ($inputs + $common + $Options)
    $cacheKey = "$obj/configure.key"
    $buildOptions = @()
    if (!(Test-Path "$obj/build.ninja") -or !(Test-Path $cacheKey) -or
        (Get-Content $cacheKey) -ne $configuration) {
        & "$cmakeBin/cmake.exe" --fresh -S $sources[$Name] -B $obj @common @Options
        # --fresh resets the root cache but can leave module objects in place.
        $buildOptions += '--clean-first'
    }
    & "$cmakeBin/cmake.exe" --build $obj --parallel $Jobs @buildOptions --target $Target
    Set-Content -Path $cacheKey -Value $configuration
    if ($Name -eq 'baresip') {
        $table = Get-Content "$obj/src/static.c" -Raw
        foreach ($module in $modules.Split(';')) {
            if (!$table.Contains("&exports_$module,")) { throw "Missing static module: $module" }
        }
    }
    $install = @()
    if ($Name -in 're', 'baresip') { $install += '--component', 'Development' }
    & "$cmakeBin/cmake.exe" --install $obj @install
}

function Test-Link {
    $triple = if ($arch -eq 'arm64-v8a') { 'aarch64-linux-android' } else { 'x86_64-linux-android' }
    $lib = "$prefix/lib"
    $so = "$work/obj/$arch/link-test.so"
    $options = @(
        "--target=$($triple)34", '-shared', '-Wl,-z,defs', '-Wl,--exclude-libs,ALL',
        '-Wl,-z,max-page-size=16384',
        '-Wl,--whole-archive', "$lib/libbaresip.a", "$lib/libre.a", '-Wl,--no-whole-archive',
        "$lib/libavcodec.a", "$lib/libx264.a", "$lib/libvpx.a", "$lib/libavutil.a",
        "$lib/libopus.a", "$lib/libg722.a", "$lib/libssl.a", "$lib/libcrypto.a",
        '-laaudio', '-llog', '-landroid', '-lz', '-lm', '-ldl', '-pthread', '-o', $so
    )
    & "$llvm/clang.exe" @options
    $loads = @(& "$llvm/llvm-readelf.exe" -lW $so | Select-String '^\s*LOAD\s')
    if (!$loads.Count -or ($loads | Where-Object { $_.Line -notmatch '0x4000\s*$' })) {
        throw "$arch failed the 16 KiB ELF link check."
    }
}

function Build-Dependencies {
    $sources = @{}
    Expand-Sources
    foreach ($arch in $Abi) {
        $prefix = "$work/prefix/$arch"
        $stamp = "$prefix/build.key"
        $key = Get-ContentKey (@($ndk, $cmakeBin, $arch, (Get-FileHash $PSCommandPath).Hash,
                (Get-FileHash "$PSScriptRoot/libg722.cmake").Hash,
                (Get-FileHash "$PSScriptRoot/build-openssl.sh").Hash,
                (Get-FileHash "$PSScriptRoot/build-video.sh").Hash) + @($sources.Values | Sort-Object))
        $required = 'lib/libbaresip.a', 'lib/libre.a', 'lib/libssl.a', 'lib/libcrypto.a',
                    'lib/libg722.a', 'lib/libopus.a', 'lib/libx264.a', 'lib/libvpx.a',
                    'lib/libavcodec.a', 'lib/libavutil.a', 'include/re/re.h', 'include/baresip.h',
                    'include/x264.h', 'include/vpx/vpx_codec.h',
                    'include/libavcodec/avcodec.h', 'include/libavutil/avutil.h'
        if ((Test-Path $stamp) -and (Get-Content $stamp) -eq $key -and
            !($required | Where-Object { !(Test-Path "$prefix/$_") })) {
            Write-Host "$arch dependencies are current."
            continue
        }
        # A failed or interrupted rebuild must never look like a usable
        # previous version when a patch is later reverted.
        if (Test-Path -LiteralPath $stamp) { Remove-Item -LiteralPath $stamp }
        Write-Host "Building native dependencies for $arch"
        Build-OpenSsl
        Build-Video 'libx264' @('lib/libx264.a', 'include/x264.h')
        Build-Video 'libvpx' @('lib/libvpx.a', 'include/vpx/vpx_codec.h')
        Build-Video 'ffmpeg' @('lib/libavcodec.a', 'lib/libavutil.a',
            'include/libavcodec/avcodec.h', 'include/libavutil/avutil.h')
        Build-CMakeLibrary 'opus' 'opus' @('-DOPUS_BUILD_TESTING=OFF')
        Build-CMakeLibrary 'libg722' 'g722_static' @(
            '-DENABLE_SHARED_LIB=OFF', '-DG722_BUILD_TEST_PROGRAMS=OFF',
            "-DCMAKE_PROJECT_libg722_INCLUDE=$root/native/libg722.cmake"
        )
        Build-CMakeLibrary 're' 're' @('-DLIBRE_BUILD_SHARED=OFF')
        Build-CMakeLibrary 'baresip' 'libbaresip.a' @(
            '-DSTATIC=ON', "-DMODULES=$modules", "-Dre_DIR=$prefix/lib/cmake/re",
            '-DMOD_PATH=/telesip/modules', '-DSHARE_PATH=/telesip/share',
            "-DRE_INCLUDE_DIR=$prefix/include/re", "-DRE_LIBRARY=$prefix/lib/libre.a",
            "-DOPUS_INCLUDE_DIR=$prefix/include", "-DOPUS_LIBRARY=$prefix/lib/libopus.a",
            "-DLIBG722_INCLUDE_DIR=$prefix/include", "-DLIBG722_LIBRARY=$prefix/lib/libg722.a",
            "-DFFMPEG_PATH=$prefix", "-DVPX_HINTS=$prefix",
            '-DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH',
            '-DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH'
        )
        Test-Link
        Set-Content -Path $stamp -Value $key
        Write-Host "$arch passed the static library and 16 KiB ELF link checks."
    }
}

New-Item -ItemType Directory -Path $cache -Force | Out-Null
# Android Studio and a CLI build may request the same native prefix concurrently.
$wait = [Diagnostics.Stopwatch]::StartNew()
while ($true) {
    try {
        $lock = [IO.File]::Open("$work/build.lock", 'OpenOrCreate', 'Write', 'None')
        break
    } catch [IO.IOException] {
        if (($_.Exception.HResult -band 0xffff) -ne 32 -or $wait.Elapsed.TotalMinutes -ge 10) { throw }
        Start-Sleep -Milliseconds 500
    }
}
try {
    Build-Dependencies
} finally {
    $lock.Dispose()
}
