$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $base
$tool='D:\Unity\Project\AndroidMediaPlayer\.build-tools'
$env:JAVA_HOME=Join-Path $tool 'jdk17\jdk-17.0.21.1+2'
$env:ANDROID_HOME=Join-Path $tool 'android-sdk'
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
$java=Join-Path $base 'app\src\main\java'
$amp=Join-Path $java 'amp\http'
$staged=Join-Path $PSScriptRoot 'c06-http'
$hashes=@{
 'LanHttpServer.java'='4a0f632e80501b1c69300a0ee0ca5299dab2556a1e308e05d170ef594266245b'
 'PasswordAccount.java'='881e4eb3c9efb9a994d56aefc5be192d4d96d584dd408046f317e4e699a2c34d'
 'Routes.java'='d9ad60fbb7519b29c49eb1a24115eba3df0ac6a18da22fe31b3fa1f2ab347656'
 'StorePlayerPorts.java'='39ba55f6f210b9c0c788ee7691928adebf3716111d8814a9a548192e66385a91'
}
foreach($item in $hashes.Keys){
 $p=Join-Path $staged $item
 if(!(Test-Path -LiteralPath $p) -or (Get-FileHash -LiteralPath $p).Hash -ne $hashes[$item]){throw "Incorrect staged backend $item"}
}
foreach($item in $hashes.Keys){Copy-Item -LiteralPath (Join-Path $staged $item) -Destination $amp -Force}
& (Join-Path $PSScriptRoot 'verify-c06-platform.ps1')
& .\gradlew.bat --offline --console=plain assembleDebug
if($LASTEXITCODE){throw "Gradle failed: $LASTEXITCODE"}
$fx=Join-Path $PSScriptRoot 'guard-fixture'
$run=Join-Path $fx ('run-'+[Guid]::NewGuid().ToString('N'))
$classes=New-Item -Path (Join-Path $run 'classes') -ItemType Directory -Force
$files=@(Get-ChildItem -LiteralPath "$fx\android","$fx\io" -Recurse -Filter '*.java'|ForEach-Object {$_.FullName})
$javac=Join-Path $env:JAVA_HOME 'bin\javac.exe'
& $javac -encoding UTF-8 --release 8 -d $classes.FullName (Join-Path $amp 'PasswordAccount.java') (Join-Path $java 'io\github\linghanliu\player\V1LanConfig.java') @files
if($LASTEXITCODE){throw "Fixture compile failed: $LASTEXITCODE"}
& (Join-Path $env:JAVA_HOME 'bin\java.exe') -cp $classes.FullName io.github.linghanliu.player.GuardFixture $run
if($LASTEXITCODE){throw "Fixture failed: $LASTEXITCODE"}
$apk=Join-Path $base 'app\build\outputs\apk\debug\app-debug.apk'
$buildTools=Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
& "$buildTools\apksigner.bat" verify --verbose $apk
if($LASTEXITCODE){throw "APK signature verify failed: $LASTEXITCODE"}
$badging=& "$buildTools\aapt.exe" dump badging $apk
if($LASTEXITCODE -or $badging[0] -notmatch "name='io\.github\.linghanliu\.player\.v1httpc06' versionCode='7' versionName='1\.0\.0-v1-http-c06'") {
 throw 'Unexpected APK identity'
}
$badging | Select-String "package:|sdkVersion:|targetSdkVersion:|native-code:"
$hash=(Get-FileHash -LiteralPath $apk).Hash.ToLowerInvariant()
$dest=Join-Path $base 'build\integration'
New-Item -ItemType Directory -Path $dest -Force | Out-Null
$snapshot=Join-Path $dest ('AndroidMediaPlayer-V1-c06-local-admin-'+$hash.Substring(0,12)+'.apk')
if(!(Test-Path -LiteralPath $snapshot)){Copy-Item -LiteralPath $apk -Destination $snapshot}
if((Get-FileHash -LiteralPath $snapshot).Hash -ne $hash){throw 'Bad snapshot SHA'}
[PSCustomObject]@{APK=$snapshot;SHA256=$hash;Bytes=(Get-Item -LiteralPath $snapshot).Length}|Format-List