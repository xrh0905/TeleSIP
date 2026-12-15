#requires -Version 7.3
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$Serial,
    [string]$Sdk = $env:ANDROID_HOME
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $out = (New-Item -ItemType Directory -Force "build/fixture-$Serial").FullName
    $file = "build/fixture-$Serial/tls-$([guid]::NewGuid()).p12"
    & keytool.exe -genkeypair -noprompt -alias fixture -storepass fixture-only -keystore $file -keyalg RSA -keysize 2048 -validity 2 -ext SAN=IP:10.0.2.2 -dname 'CN=TeleSIP fixture'
    $server = Start-Process -WindowStyle Hidden -PassThru -FilePath (Get-Command java.exe).Source `
        -ArgumentList 'tests/pbx/src/main/java/UntrustedTls.java',$file -RedirectStandardOutput "$out/tls.log" -RedirectStandardError "$out/tls-error.log"
    try {
        $limit = (Get-Date).AddSeconds(30)
        while (!(Select-String -Path "$out/tls.log" -Pattern '^Ready' -Quiet)) {
            if ($server.HasExited -or (Get-Date) -gt $limit) { throw "TLS fixture startup failed. Check $out/tls-error.log." }
            Start-Sleep -Milliseconds 250
        }
        $profile = @{server='10.0.2.2';username='lab';port='15089';transport='tls';encryption='srtp-mand'}
        & ./tests/device.ps1 -Sdk $Sdk -Serial $Serial -Provision -Account $profile -Scenario reject
        if (!$server.WaitForExit(10000) -or $server.ExitCode -ne 0 -or
            !(Select-String -Path "$out/tls.log" -Pattern 'Rejected TLS handshake.*unknown_ca' -Quiet)) {
            throw "Expected an unknown_ca alert. Check $out/tls.log."
        }
    } finally {
        if (!$server.HasExited) { Stop-Process -InputObject $server }
        Remove-Item -LiteralPath $file
    }
} finally {
    Pop-Location
}
