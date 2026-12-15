#requires -Version 7.3
# Requires a disposable phone AVD with an enabled virtual SIM and at least one TeleSIP call.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$Serial,
    [string]$Sdk = $env:ANDROID_HOME
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$adb = Join-Path $Sdk 'platform-tools/adb.exe'
$pkg = 'io.github.xrh0905.telesip'
$runner = "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
$number = '5550107'
function Invoke-TestPhone { & $adb -s $Serial @args }
if ((Invoke-TestPhone shell getprop ro.kernel.qemu).Trim() -ne '1') { throw 'Expected a disposable Android emulator.' }
$path = (New-Item -ItemType Directory -Force "$PSScriptRoot/../build/fixture-$Serial").FullName
function Wait-TestSignal([string]$Expected) {
    $deadline = (Get-Date).AddSeconds(45)
    $PSNativeCommandUseErrorActionPreference = $false
    do {
        $state = Invoke-TestPhone shell run-as $pkg cat files/test-sim-ready 2>$null
        if ($state -eq $Expected) { return }
        if ($test.HasExited -or (Get-Date) -gt $deadline) { throw "Virtual SIM failed to reach $Expected. See $path/cellular.log" }
        Start-Sleep -Milliseconds 500
    } while ($true)
}
try {
    foreach ($permission in 'READ_PHONE_STATE','READ_CALL_LOG') {
        Invoke-TestPhone shell pm revoke $pkg "android.permission.$permission"
    }
    $denied = Invoke-TestPhone shell am instrument -w -e system yes -e class "$pkg.DeviceTest#restrictedHistory" $runner
    if (!($denied -match 'OK \(1 test\)')) { throw 'History should be unavailable without permission.' }
    foreach ($permission in 'READ_CALL_LOG','READ_PHONE_STATE') {
        Invoke-TestPhone shell pm grant $pkg "android.permission.$permission"
    }
    $options = @('-s',$Serial,'shell','am','instrument','-w','-e','system','yes','-e','class',"$pkg.DeviceTest#cellularHistory",$runner)
    $test = Start-Process -WindowStyle Hidden -FilePath $adb -ArgumentList $options -PassThru -RedirectStandardOutput "$path/cellular.log" -RedirectStandardError "$path/cellular.err"
    Wait-TestSignal 'idle'
    try {
        # The emulator console injects a local incoming call. No outgoing request or carrier is involved.
        Invoke-TestPhone emu gsm call $number
        Wait-TestSignal 'connected'
    } finally {
        Invoke-TestPhone emu gsm cancel $number
    }
    if (!$test.WaitForExit(50000) -or !(Select-String -Path "$path/cellular.log" -Pattern 'OK \(1 test\)' -Quiet)) {
        throw "System call integration failed. See $path/cellular.log"
    }
    Write-Host 'Verified denied access, virtual SIM ringing/active/idle, both call sources and pagination.'
} finally {
    foreach ($permission in 'READ_PHONE_STATE','READ_CALL_LOG') {
        Invoke-TestPhone shell pm revoke $pkg "android.permission.$permission"
    }
}
