#requires -Version 7.3
[CmdletBinding(DefaultParameterSetName = 'Emulator')]
param(
    [Parameter(ParameterSetName = 'Emulator', Mandatory)]
    [ValidatePattern('^emulator-[0-9]+$')][string]$Serial,
    [Parameter(ParameterSetName = 'Emulator')][string]$Sdk = $env:ANDROID_HOME,
    [Parameter(ParameterSetName = 'Offline', Mandatory)][switch]$SelfTest
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = Split-Path -Parent $PSScriptRoot
$source = 'tests/pbx/src/main/java/SecurePeer.java'
$server = $null
$store = $null
Push-Location $root
try {
    if ($SelfTest) {
        # Source-file mode compiles in memory. No keystore, listener, emulator or adb.
        & java.exe $source --self-test
        return
    }
    if (!$Sdk) { throw 'Provide -Sdk or set ANDROID_HOME.' }
    $adb = Join-Path $Sdk 'platform-tools/adb.exe'
    if ((& $adb -s $Serial shell getprop ro.kernel.qemu).Trim() -ne '1') {
        throw 'Expected a disposable Android emulator.'
    }
    $out = (New-Item -ItemType Directory -Force "build/fixture-$Serial").FullName
    $log = Join-Path $out 'secure.log'
    $errors = Join-Path $out 'secure-error.log'
    $store = "build/fixture-$Serial/secure-$([guid]::NewGuid()).p12"
    # Keep the one-use secret off the command line and out of child adb processes.
    $previous = $env:TELESIP_PEER_PASSWORD
    try {
        $env:TELESIP_PEER_PASSWORD = [guid]::NewGuid().ToString('N')
        & keytool.exe -genkeypair -noprompt -alias fixture -storetype PKCS12 -storepass:env TELESIP_PEER_PASSWORD `
            -keystore $store -keyalg RSA -keysize 2048 -validity 1 -ext SAN=IP:10.0.2.2 -dname 'CN=TeleSIP handover fixture'
        $server = Start-Process -FilePath (Get-Command java.exe).Source -WorkingDirectory $root -ArgumentList $source,$store `
            -WindowStyle Hidden -PassThru -RedirectStandardOutput $log -RedirectStandardError $errors
    } finally {
        $env:TELESIP_PEER_PASSWORD = $previous
    }
    $deadline = (Get-Date).AddSeconds(30)
    while (!(Test-Path -LiteralPath $log) -or !(Select-String -LiteralPath $log -Pattern '^Ready TLS loopback 15090$' -Quiet)) {
        if ($server.HasExited -or (Get-Date) -gt $deadline) {
            throw "Secure peer startup failed. Check $errors and loopback TLS port 15090."
        }
        Start-Sleep -Milliseconds 200
    }
    $profile = @{
        server = '10.0.2.2'; username = 'lab'; port = '15090'; transport = 'tls'
        ignoreTlsErrors = 'true'; encryption = 'srtp-mand'; codecs = 'PCMU'; mwi = 'false'
    }
    & ./tests/device.ps1 -Serial $Serial -Sdk $Sdk -Scenario handover -Destination 9010 -Provision -Account $profile
    if (!$server.WaitForExit(15000) -or $server.ExitCode -ne 0) {
        throw "Secure peer did not complete. Check $log and $errors."
    }
    $pass = Select-String -LiteralPath $log -Pattern '^PASS TLS handover recoveries=(\d+) registrationFlows=\d+ authenticatedPackets=\d+ BYE=200$'
    if (!$pass -or [int]$pass.Matches[0].Groups[1].Value -lt 3) {
        throw "Missing TLS handover evidence. Check $log."
    }
    Write-Output $pass.Line
} finally {
    if ($server -and !$server.HasExited) { Stop-Process -InputObject $server }
    if ($store -and (Test-Path -LiteralPath $store)) { Remove-Item -LiteralPath $store }
    Pop-Location
}
