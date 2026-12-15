#requires -Version 7.3
[CmdletBinding()]
param(
    [string] $Sdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT })
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Set-StrictMode -Version Latest
$root = (Resolve-Path "$PSScriptRoot/../..").Path
$src = "$root/build/native/source"
$outDir = "$root/build/pcm-test"
if (!(Test-Path "$src/re/include/re.h") -or !(Test-Path "$src/baresip/include/baresip.h")) {
    throw 'Run native/build.ps1 first to prepare the pinned re and baresip headers.'
}
New-Item -ItemType Directory -Path $outDir -Force | Out-Null

$flags = @('-std=c11', '-O2', '-Wall', '-Wextra', '-Werror', '-DRELEASE',
    '-DHAVE_ATOMIC', '-DHAVE_INTTYPES_H', '-isystem', "$src/re/include",
    '-isystem', "$src/baresip/include")
$binary = "$outDir/pcm-test"
if ($IsWindows) {
    if (!$Sdk) { throw 'Set ANDROID_HOME or pass -Sdk.' }
    $compiler = "$Sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe"
    $vswhere = "$([Environment]::GetFolderPath('ProgramFilesX86'))/Microsoft Visual Studio/Installer/vswhere.exe"
    $vs = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (!$vs) { throw 'Install Visual Studio C++ x64 Build Tools.' }
    $vc = (Get-ChildItem -Directory "$vs/VC/Tools/MSVC" |
        Where-Object { Test-Path "$($_.FullName)/lib/x64/libcmt.lib" } |
        Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1).FullName
    $kits = Get-ItemPropertyValue -Path 'HKLM:\SOFTWARE\Microsoft\Windows Kits\Installed Roots' -Name KitsRoot10
    $ver = (Get-ChildItem -Directory "$kits/Include" | Where-Object {
        (Test-Path "$($_.FullName)/um/WinSock2.h") -and (Test-Path "$kits/Lib/$($_.Name)/ucrt/x64/libucrt.lib")
    } | Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1).Name
    $flags += @('--target=x86_64-pc-windows-msvc', '-DWIN32',
        '-D_USE_MATH_DEFINES', '-isystem', "$vc/include", '-isystem', "$kits/Include/$ver/ucrt",
        '-isystem', "$kits/Include/$ver/shared", '-isystem', "$kits/Include/$ver/um")
    $binary += '.exe'
    $obj = "$outDir/pcm-test.obj"
    & $compiler @flags -c "$PSScriptRoot/pcm_test.c" -o $obj
    $libPaths = @("/LIBPATH:$vc/lib/x64", "/LIBPATH:$kits/Lib/$ver/um/x64", "/LIBPATH:$kits/Lib/$ver/ucrt/x64")
    & "$vc/bin/Hostx64/x64/link.exe" /nologo @libPaths $obj libcmt.lib libvcruntime.lib libucrt.lib kernel32.lib "/OUT:$binary"
} else {
    $compiler = if ($env:CC) { $env:CC } else { 'cc' }
    $flags += @('-D_DEFAULT_SOURCE', '-DHAVE_PTHREAD', '-DHAVE_SYS_TYPES_H')
    & $compiler @flags "$PSScriptRoot/pcm_test.c" -o $binary -lm
}
& $binary
