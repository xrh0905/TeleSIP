#requires -Version 7.3
# English disposable Google APIs AVD only. Overwrites TeleSIP's test profile and reboots the AVD twice.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$Serial,
    [string]$Sdk = $env:ANDROID_HOME
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$adb = Join-Path $Sdk 'platform-tools/adb.exe'
$pkg = 'io.github.xrh0905.telesip'
$dump = '/data/local/tmp/telesip-lifecycle.xml'
function Invoke-LabDevice { & $adb -s $Serial @args }
if ((Invoke-LabDevice shell getprop ro.kernel.qemu).Trim() -ne '1') { throw 'Expected a disposable emulator.' }
function Wait-LabState([scriptblock]$Ready, [string]$Label, [int]$Seconds=60) {
    $limit = (Get-Date).AddSeconds($Seconds)
    do {
        if (& $Ready) { Write-Host "Verified $Label"; return }
        if ((Get-Date) -gt $limit) { throw "Timeout: $Label" }
        Start-Sleep -Seconds 1
    } while ($true)
}
function Read-LabScreen {
    # Pull the XML so Windows console encoding cannot corrupt non-ASCII UI text.
    $local = Join-Path ([IO.Path]::GetTempPath()) "telesip-lifecycle-$Serial.xml"
    for ($attempt = 0; $attempt -lt 5; ++$attempt) {
        Invoke-LabDevice shell uiautomator dump $dump | Out-Null
        Invoke-LabDevice pull $dump $local 2>$null | Out-Null
        try {
            $xml = [xml][IO.File]::ReadAllText($local, [Text.Encoding]::UTF8)
            if ($xml.DocumentElement -and $xml.DocumentElement.Name -eq 'hierarchy') { return $xml }
        } catch { }
        Start-Sleep -Milliseconds 500
    }
    throw 'Could not read TeleSIP UI hierarchy.'
}
function Select-LabItem([string]$Name, [switch]$Tap) {
    $deadline = (Get-Date).AddSeconds(30)
    do {
        $view = Read-LabScreen
        $item = $view.SelectSingleNode("//*[@package='$pkg' and (@text='$Name' or @content-desc='$Name')]")
        if ($item) {
            if ($Tap) {
                if ($item.bounds -notmatch '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') { throw 'Unexpected bounds.' }
                $x = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
                $y = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
                Invoke-LabDevice shell input tap $x $y
            }
            return
        }
        if ((Get-Date) -gt $deadline) { throw "Could not find TeleSIP item: $Name" }
    } while ($true)
}
function Open-LabSettings {
    Invoke-LabDevice shell input keyevent KEYCODE_WAKEUP
    Invoke-LabDevice shell wm dismiss-keyguard
    Invoke-LabDevice shell am start -W -n "$pkg/.ui.MainActivity" | Out-Null
    $view = Read-LabScreen
    if (!$view.SelectSingleNode("//*[@package='$pkg' and @text='System line']")) { Select-LabItem 'Settings' -Tap }
    Select-LabItem 'Enabled'
}
function Restart-LabDevice {
    $previous = (Invoke-LabDevice shell cat /proc/sys/kernel/random/boot_id).Trim()
    Invoke-LabDevice reboot
    Start-Sleep -Seconds 5
    $PSNativeCommandUseErrorActionPreference = $false
    Wait-LabState {
        ((Invoke-LabDevice shell getprop sys.boot_completed 2>$null) -eq '1') -and
            ((Invoke-LabDevice shell cat /proc/sys/kernel/random/boot_id 2>$null) -ne $previous)
    } 'AVD reboot' 240
    Invoke-LabDevice shell input keyevent KEYCODE_WAKEUP
    Invoke-LabDevice shell wm dismiss-keyguard
}
function Get-LabRegistrations { @(Select-String -Path $log -Pattern '^Registered$').Count }
function Test-LabListener {
    $services = (Invoke-LabDevice shell dumpsys activity services $pkg) -join ' '
    $services.Contains('.StandbyService') -and $services.Contains('isForeground=true') -and !$services.Contains('.MediaService')
}
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $dir = (New-Item -ItemType Directory -Force "build/fixture-$Serial").FullName
    $log = "$dir/lifecycle.log"
    $account = @{server='10.0.2.2';username='lab';port='15088';transport='udp';mwi='false';codecs='PCMU'}
    & ./tests/device.ps1 -Serial $Serial -Sdk $Sdk -Install -Provision -Account $account -Scenario smoke
    Invoke-LabDevice install -r dist/TeleSIP-test.apk
    $java = (Get-Command java.exe).Source
    $server = Start-Process -FilePath $java -ArgumentList '-cp','tests/pbx/build/install/pbx/lib/*','LocalPeer' -WindowStyle Hidden -PassThru -RedirectStandardOutput $log -RedirectStandardError "$dir/lifecycle.err"
    try {
        Wait-LabState { Select-String -Path $log -Pattern 'Local SIP fixture ready' -Quiet } 'loopback PBX' 15
        Open-LabSettings
        Select-LabItem 'Receive calls in background' -Tap
        Wait-LabState { (Get-LabRegistrations) -gt 0 -and (Test-LabListener) } 'R8 build standby without call media'
        $beforeForceStop = Get-LabRegistrations
        Invoke-LabDevice shell am force-stop $pkg
        Wait-LabState { !(Test-LabListener) } 'background service force stopped'
        Invoke-LabDevice shell am start -W -n "$pkg/.ui.MainActivity" | Out-Null
        Open-LabSettings
        Wait-LabState { (Test-LabListener) -and (Get-LabRegistrations) -gt $beforeForceStop } 'standby restored after reopening app' 60
        $view = Read-LabScreen
        if (!$view.SelectSingleNode("//*[@package='$pkg' and @text='Keeps your SIP registration active. Turning this off leaves ongoing calls connected.']")) { throw 'Background reception turned off after reopen.' }
        Write-Host 'Verified system force-stop does not clear background reception preference.'
        Select-LabItem 'Registered'
        Invoke-LabDevice shell pm revoke $pkg android.permission.POST_NOTIFICATIONS
        Open-LabSettings
        Select-LabItem 'Status notifications are hidden. Use this switch to stop listening for calls.'
        Select-LabItem 'Registered'
        Write-Host 'Verified reception state with notifications denied.'
        Invoke-LabDevice shell input keyevent KEYCODE_BACK
        Select-LabItem 'SIP Do Not Disturb'
        $view = Read-LabScreen
        if (!$view.SelectSingleNode("//*[@package='$pkg' and @text='Replying busy']")) {
            Select-LabItem 'SIP Do Not Disturb' -Tap
        }
        Select-LabItem 'Replying busy'
        Invoke-LabDevice shell input keyevent KEYCODE_HOME
        $before = Get-LabRegistrations
        Restart-LabDevice
        Wait-LabState { (Get-LabRegistrations) -gt $before -and (Test-LabListener) } 'boot registration before opening UI' 100
        Invoke-LabDevice shell am start -W -n "$pkg/.ui.MainActivity" | Out-Null
        Select-LabItem 'Replying busy'
        Write-Host 'Verified SIP Do Not Disturb persisted with background reception after reboot.'
        Select-LabItem 'SIP Do Not Disturb' -Tap
        Wait-LabState {
            $view = Read-LabScreen
            $view.SelectSingleNode("//*[@package='$pkg' and @text='SIP Do Not Disturb']") -and
                !$view.SelectSingleNode("//*[@package='$pkg' and @text='Replying busy']")
        } 'SIP Do Not Disturb off'
        Open-LabSettings
        Select-LabItem 'Registered'
        Invoke-LabDevice shell pm revoke $pkg android.permission.RECORD_AUDIO
        Open-LabSettings
        Select-LabItem 'Allow microphone and resume'
        Wait-LabState { !(Test-LabListener) } 'paused while microphone permission missing'
        Invoke-LabDevice shell input keyevent KEYCODE_HOME
        Invoke-LabDevice shell pm grant $pkg android.permission.RECORD_AUDIO
        Open-LabSettings
        Select-LabItem 'Registered'
        Select-LabItem 'Receive calls in background' -Tap
        Wait-LabState { !(Test-LabListener) } 'stopped listener'
        Select-LabItem 'Not registered'
        Start-Sleep -Seconds 4
        $before = Get-LabRegistrations
        Restart-LabDevice
        Start-Sleep -Seconds 20
        Open-LabSettings
        Select-LabItem 'Not registered'
        if ((Test-LabListener) -or (Get-LabRegistrations) -ne $before) { throw 'Standby restarted unexpectedly.' }
        Write-Host 'Verified persisted opt-out and enabled system account after reboot.'
        Invoke-LabDevice shell input keyevent KEYCODE_BACK
        Invoke-LabDevice shell am start -W -a android.intent.action.DIAL -d 'tel:1000' -n "$pkg/.ui.MainActivity" | Out-Null
        Select-LabItem 'Call' -Tap
        Select-LabItem 'Confirm call'
        if (Select-String -Path $log -Pattern '^INVITE' -Quiet) { throw 'External number dialed without confirmation.' }
        Select-LabItem 'Call' -Tap
        Wait-LabState { Select-String -Path $log -Pattern '^ACK$' -Quiet } 'R8 on-demand call'
        Start-Sleep -Seconds 3
        Invoke-LabDevice shell input keyevent KEYCODE_ENDCALL
        Wait-LabState { Select-String -Path $log -Pattern '^BYE acknowledged .*remaining=0' -Quiet } 'R8 call release'
        Write-Host 'Lifecycle and minified APK tests passed.'
    } finally {
        if (!$server.HasExited) { Stop-Process -InputObject $server }
        Invoke-LabDevice shell pm grant $pkg android.permission.POST_NOTIFICATIONS
        Invoke-LabDevice shell pm grant $pkg android.permission.RECORD_AUDIO
        Invoke-LabDevice shell rm -f $dump
    }
} finally {
    Pop-Location
}
