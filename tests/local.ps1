#requires -Version 7.3
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$Serial,
    [string]$Sdk = $env:ANDROID_HOME,
    [switch]$SkipBuild,
    [switch]$Mirror,
    [switch]$Extended,
    [switch]$MetadataOnly
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$adb = Join-Path $Sdk 'platform-tools/adb.exe'
if ((& $adb -s $Serial shell getprop ro.kernel.qemu).Trim() -ne '1') { throw 'Only disposable emulators are supported.' }
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $env:ANDROID_HOME = (Resolve-Path -LiteralPath $Sdk).Path
    if (!$SkipBuild) {
        $options = @()
        if ($Mirror) { $options += '-Pmirror=cn' }
        & ./gradlew.bat @options :tests:pbx:installDist :app:assembleDebug :app:assembleDebugAndroidTest
    }
    $path = (New-Item -ItemType Directory -Force "build/fixture-$Serial").FullName
    $out = "$path/service.log"
    $java = (Get-Command java.exe).Source
    $server = Start-Process -FilePath $java -ArgumentList '-cp','tests/pbx/build/install/pbx/lib/*','LocalPeer' -WindowStyle Hidden -PassThru -RedirectStandardOutput $out -RedirectStandardError "$path/error.log"
    try {
        $limit = (Get-Date).AddSeconds(20)
        while (!(Select-String -Path $out -Pattern 'Local SIP fixture ready' -Quiet)) {
            if ($server.HasExited -or (Get-Date) -gt $limit) { throw "Check $path/error.log. Local UDP and TCP port 15088 must be available." }
            Start-Sleep -Milliseconds 250
        }
        $account = @{server='10.0.2.2';username='lab';port='15088';transport='udp';mwi='true';mwiTarget='2000';voicemail='*97';codecs='PCMU'}
        function Invoke-LocalCase {
            param([string]$Scenario,[string]$Destination='1000',[switch]$Provision,[switch]$Install)
            Write-Host "Running $Scenario"
            & ./tests/device.ps1 -Sdk $Sdk -Serial $Serial -Install:$Install -Provision:$Provision -Account $account -Scenario $Scenario -Destination $Destination
        }
        function Test-LineMetadata {
            $account = @{server='10.0.2.2';username='lab';port='15088';transport='udp';lineName='Studio';codecs='PCMU'}
            Invoke-LocalCase actions -Provision
            if ([int](& $adb -s $Serial shell getprop ro.build.version.sdk) -ge 35) {
                $result = & $adb -s $Serial shell am instrument -w -e system yes -e class 'io.github.xrh0905.telesip.DeviceTest#reconcilePhoneAccounts' io.github.xrh0905.telesip.test/androidx.test.runner.AndroidJUnitRunner
                $result | Set-Content "$path/line-recovery.log"
                if (!($result -match 'OK \(1 test\)')) { throw "PhoneAccount reconciliation failed. Check $path/line-recovery.log" }
                Write-Host 'Verified cleanup of obsolete lines and preservation of the enabled account.'
            }
            foreach ($user in 'quiet','named','anonymous') {
                $account.username = $user
                $account.shortDescription = 'Reception'
                Invoke-LocalCase $user -Provision
                if (!(Select-String -Path $out -Pattern "^PASS $user answered$" -Quiet)) { throw "Missing answer for $user" }
            }
            if (!(Select-String -Path $out -Pattern '^PASS quiet 486$' -Quiet)) { throw 'Missing busy response for Do Not Disturb.' }
            $account.username = 'lab'
            $orders = @(
                'PCMU,PCMA,opus,G722', 'PCMA,G722,PCMU,opus', 'opus,PCMU,G722', 'G722,opus,PCMA',
                'opus,G722,PCMA,PCMU', 'opus', 'G722', 'opus,G722,PCMA,PCMU', 'PCMA,G722,PCMU,opus',
                'opus', 'opus'
            )
            for ($n = 0; $n -lt $orders.Count; ++$n) {
                $destination = [string](9020 + $n)
                $account.displayName = if ($n -le 3) { '测试 Alice' } elseif ($n -eq 5) { '值班 "A" \ Team' } else { '' }
                $account.codecs = $orders[$n]
                $expected = if ($n -eq 4) { 'PCMU' } else { $account.codecs.Split(',')[0] }
                Write-Host "Checking SDP and RTP for $destination"
                Invoke-LocalCase codec $destination -Provision
                if (!(Select-String -Path $out -Pattern "^PASS INVITE $destination $expected$" -Quiet) -or
                    (Select-String -Path $out -Pattern '^FAIL INVITE ' -Quiet)) { throw "Offer or media failed for $destination." }
            }
            $proof = @(Get-Content -LiteralPath $out | Where-Object { $_ -match '^(PASS|FAIL) OPUS (9029|9030) ' })
            $expectedProof = 'PASS OPUS 9029 narrow','PASS OPUS 9030 wide','PASS OPUS 9030 held','PASS OPUS 9030 resumed wide'
            if (($proof -join ',') -cne ($expectedProof -join ',')) { throw "Unexpected Opus bandwidth sequence $proof" }
        }
        Invoke-LocalCase smoke -Install -Provision
        if ($MetadataOnly) {
            Test-LineMetadata
            Write-Host 'Line metadata, caller privacy, Do Not Disturb and codec cases passed.'
            return
        }
        $ui = 'io.github.xrh0905.telesip.ui.DialerTest,io.github.xrh0905.telesip.ui.DialFormatterTest'
        $suite = & $adb -s $Serial shell am instrument -w -e class $ui io.github.xrh0905.telesip.test/androidx.test.runner.AndroidJUnitRunner
        $suite | Set-Content "$path/ui.log"
        if (!($suite -match 'OK \([0-9]+ tests\)')) { throw "UI tests failed. See $path/ui.log" }
        Invoke-LocalCase mwi
        Invoke-LocalCase early '9002PP23W4#'
        if (!(Select-String -Path $out -Pattern 'Expected sequence verified' -Quiet)) { throw 'Wrong RTP sequence' }
        $stamp = Select-String -Path $out -Pattern 'RTP event 1 at (\d+)ms' | Select-Object -First 1
        if ([int]$stamp.Matches[0].Groups[1].Value -lt 3900) { throw 'Post-dial sent early.' }
        Invoke-LocalCase demand
        Invoke-LocalCase two
        Invoke-LocalCase swap '9003PW2'
        if (@(Select-String -Path $out -Pattern 'isolated=True').Count -ne 2 -or
            (Select-String -Path $out -Pattern 'isolated=False' -Quiet)) { throw 'Cross-dialog DTMF failure.' }
        Invoke-LocalCase cancel '9000'
        Invoke-LocalCase busy '9001'
        Invoke-LocalCase stopDuringCall
        Invoke-LocalCase restart
        if ($Extended) {
            Invoke-LocalCase holdRefused '9004'
            Invoke-LocalCase holdInvalid '9005'
            if (!(Select-String -Path $out -Pattern 'ACK after invalid answer' -Quiet)) { throw 'Invalid 2xx ACK missing.' }
            Invoke-LocalCase bye '9006'
            if (!(Select-String -Path $out -Pattern 'Duplicate 2xx acknowledged' -Quiet)) { throw 'Second ACK missing.' }
            Invoke-LocalCase quality '9007'
            Invoke-LocalCase quality '9014'
            if (@(Select-String -Path $out -Pattern '^PASS RTCP RR PCMU/8000$').Count -lt 2) { throw 'RTCP report missing.' }
            $account.codecs = 'opus'
            Invoke-LocalCase rtpClock '9008' -Provision
            Invoke-LocalCase rtpClock '9009'
            foreach ($rate in 8000,48000) {
                if (!(Select-String -Path $out -Pattern "^PASS RFC4733 Opus/48000 telephone-event/$rate$" -Quiet)) { throw "DTMF clock $rate failed." }
            }
            $account.codecs = 'PCMU'
            Invoke-LocalCase smoke -Provision
            Invoke-LocalCase handover '9010'
            if (@(Select-String -Path $out -Pattern '^NET 9010 reINVITE hold=false .*sdpPortChanged=true').Count -lt 3) {
                throw 'Expected three separate media port changes on handover.'
            }
            Invoke-LocalCase heldHandover '9010'
            Invoke-LocalCase rapidHandover '9013'
            if (!(Select-String -Path $out -Pattern '^PASS late reINVITE ACK$' -Quiet)) { throw 'Late answer did not receive ACK.' }
            Invoke-LocalCase dropout '9011'
            if (!(Select-String -Path $out -Pattern '^NET 9011 RTP dropped$' -Quiet) -or
                !(Select-String -Path $out -Pattern '^NET 9011 RTP resumed$' -Quiet)) { throw 'RTP dropout was not recovered.' }
            Invoke-LocalCase noMedia '9012'
            if (!(Select-String -Path $out -Pattern '^NET 9012 RTP dropped$' -Quiet)) { throw 'Missing permanent media failure.' }
            Invoke-LocalCase network
            Invoke-LocalCase renew
            $account.username='retry'
            Invoke-LocalCase retryAfter -Provision
            if (Select-String -Path $out -Pattern 'Retry-After violated' -Quiet) { throw 'Retry-After violated.' }
            $account.username='resubscribe'
            Invoke-LocalCase resubscribe -Provision
            if (!(Select-String -Path $out -Pattern 'Resubscribed MWI' -Quiet)) { throw 'Subscription missing.' }
            $account.username='mwirenew'
            $account.password='fixture'
            Invoke-LocalCase mwiRefresh -Provision
            if (!(Select-String -Path $out -Pattern '^PASS MWI in-dialog Digest count=5$' -Quiet)) { throw 'Subscription refresh failed.' }
            $account.Remove('password')
        }
        $account.username='inbound'
        Invoke-LocalCase decline -Provision
        Invoke-LocalCase deflect
        if (!(Select-String -Path $out -Pattern '^PASS deflect sip:7001@10\.0\.2\.2:15088;transport=udp$' -Quiet)) { throw 'Deflect Contact header missing.' }
        Invoke-LocalCase incoming
        if ($Extended) {
            Invoke-LocalCase locked
            Invoke-LocalCase recoveryIncoming
        }
        $account.username='denied'
        Invoke-LocalCase reject -Provision
        $account.username='lab'
        $account.dtmf='info'
        Invoke-LocalCase postdial '1000P23W4#' -Provision
        if (@(Select-String -Path $out -Pattern '^INFO$').Count -ne 4) { throw 'Unexpected SIP INFO count' }
        Invoke-LocalCase keypad
        $lengths = @(Select-String -Path $out -Pattern '^INFO length (\d+)' | ForEach-Object { [int]$_.Matches[0].Groups[1].Value })
        if ($lengths.Count -ne 9 -or ($lengths | Measure-Object -Minimum).Minimum -lt 80 -or $lengths[-1] -lt 800) {
            throw 'Unexpected long or rapid SIP INFO events.'
        }
        if ($Extended) {
            $account.transport = 'tcp'
            $account.mwi = 'false'
            Invoke-LocalCase bye -Provision
            & ./tests/tls.ps1 -Serial $Serial -Sdk $Sdk -VerifyException
            & ./tests/secure.ps1 -Serial $Serial -Sdk $Sdk
            Test-LineMetadata
            $account.transport = 'udp'
            $account.mwi = 'true'
            Invoke-LocalCase smoke -Provision
        }
        Write-Host "Local scenarios passed. See $path"
    } finally {
        if (!$server.HasExited) { Stop-Process -InputObject $server }
    }
} finally {
    Pop-Location
}
