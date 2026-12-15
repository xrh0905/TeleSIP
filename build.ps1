param([string]$Sdk = $(if ($env:ANDROID_HOME) {$env:ANDROID_HOME} else {'D:\AndroidSDK'}))
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$bt = "$Sdk\build-tools\36.0.0"
$api = "$Sdk\platforms\android-37.0\android.jar"
function Invoke-BuildTool($exe) {
    & $exe @args
    if ($LASTEXITCODE) {throw "$exe failed ($LASTEXITCODE)"}
}
$key = "$HOME\.android\debug.keystore"
if (!(Test-Path $key)) {
    New-Item -Force -ItemType Directory "$HOME\.android" | Out-Null
    Invoke-BuildTool keytool -genkeypair -keystore $key -storepass android -keypass android -alias androiddebugkey -keyalg RSA -validity 10000 -dname 'CN=Android Debug'
}
$work = "build\$([guid]::NewGuid())"
New-Item -ItemType Directory "$work\classes" | Out-Null
Invoke-BuildTool "$bt\aapt2.exe" link -I $api --manifest AndroidManifest.xml -o "$work\base.apk"
Invoke-BuildTool javac -encoding UTF-8 --release 8 -classpath $api -d "$work\classes" (Get-ChildItem src\*.java).FullName
Invoke-BuildTool jar cf "$work\app.jar" -C "$work\classes" .
Invoke-BuildTool "$bt\d8.bat" --lib $api --min-api 34 --output $work "$work\app.jar"
Invoke-BuildTool jar uf "$work\base.apk" -C $work classes.dex
Invoke-BuildTool "$bt\zipalign.exe" -f 4 "$work\base.apk" "$work\aligned.apk"
Invoke-BuildTool "$bt\apksigner.bat" sign --ks $key --ks-key-alias androiddebugkey --ks-pass pass:android --out TelecomProbe.apk "$work\aligned.apk"
Invoke-BuildTool "$bt\apksigner.bat" verify --verbose TelecomProbe.apk
Get-FileHash TelecomProbe.apk
