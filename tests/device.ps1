#requires -Version 7.3
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$Serial,
    [string]$Sdk = $env:ANDROID_HOME,
    [switch]$Install,
    [switch]$Provision,
    [hashtable]$Account,
    [ValidateSet('smoke','register','audio','incoming','call','stopDuringCall','postdial','reject','two','mwi','bye','echo','demand','restart','network','early','busy','cancel','decline','deflect','locked','renew','standby','swap','retryAfter','recoveryIncoming','keypad','resubscribe','holdRefused','holdInvalid','rtpClock','quality','mwiRefresh','handover','heldHandover','rapidHandover','dropout','noMedia','quiet','named','anonymous','actions','codec')]
    [string]$Scenario = 'smoke',
    [string]$Destination
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$adb = Join-Path $Sdk 'platform-tools/adb.exe'
$pkg = 'io.github.xrh0905.telesip'
$root = Split-Path -Parent $PSScriptRoot
function Invoke-EmulatorAdb { & $adb -s $Serial @args }
function Invoke-DeviceCase([string]$Case, [string[]]$Options) {
    $out = Invoke-EmulatorAdb shell am instrument -w -r -e class "$pkg.DeviceTest#$Case" @Options "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
    if (($out -join "`n") -notmatch 'OK \(1 test\)') {
        $out | Where-Object { $_ -match 'Exception|Error|timed out|Failed|FAILURES|INSTRUMENTATION_RESULT' }
        throw "Device test failed: $Case"
    }
    Write-Output "$Case passed"
}
if ((Invoke-EmulatorAdb shell getprop ro.kernel.qemu).Trim() -ne '1') { throw 'Expected an Android emulator.' }
if ($Install) {
    Invoke-EmulatorAdb install -r "$root/app/build/outputs/apk/debug/app-debug.apk"
    Invoke-EmulatorAdb install -r "$root/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
}
if ($Provision) {
    if (!$Account) { throw 'Pass a test account hashtable using -Account.' }
    foreach ($permission in 'CALL_PHONE','RECORD_AUDIO','READ_PHONE_NUMBERS','POST_NOTIFICATIONS') {
        Invoke-EmulatorAdb shell pm grant $pkg "android.permission.$permission"
    }
    if ([int](Invoke-EmulatorAdb shell getprop ro.build.version.sdk) -ge 37) {
        Invoke-EmulatorAdb shell pm grant $pkg android.permission.ACCESS_LOCAL_NETWORK
    }
    # EOF-delimited private stdin. No credentials on the command line or in shared storage.
    Invoke-EmulatorAdb shell run-as $pkg mkdir -p files
    ($Account | ConvertTo-Json -Compress) | & $adb -s $Serial shell -T "run-as $pkg sh -c 'cat > files/test-input'"
    Invoke-DeviceCase configureEmulator @('-e','provision','yes')
    $id = (Invoke-EmulatorAdb shell run-as $pkg cat files/test-handle).Trim()
    [void][Guid]::Parse($id)
    if ([int](Invoke-EmulatorAdb shell getprop ro.build.version.sdk) -ge 37) {
        Invoke-EmulatorAdb shell cmd telecom set-phone-account-enabled "$pkg/.telecom.SipConnectionService" $id 0
    } else {
        Invoke-EmulatorAdb shell telecom set-phone-account-enabled "$pkg/.telecom.SipConnectionService" $id 0
    }
}
if ($Scenario -eq 'smoke') {
    Invoke-DeviceCase openDialer @()
} else {
    if ($Scenario -notin 'register','incoming','reject','mwi','mwiRefresh','restart','network','decline','deflect','locked','renew','standby','retryAfter','recoveryIncoming','resubscribe','named','anonymous','quiet','actions') {
        if (!$Destination) { throw 'A test destination is required.' }
        $Destination | & $adb -s $Serial shell -T "run-as $pkg sh -c 'cat > files/test-call'"
    }
    Invoke-DeviceCase live @('-e','live','yes','-e','scenario',$Scenario)
}
