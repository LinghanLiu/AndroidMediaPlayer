$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
if($base -ne 'D:\Unity\Project\AndroidMediaPlayer-v1-http-c05'){throw 'Wrong C05 working copy'}
$checks=@{
 'LanHttpServer.java'='337db98aab1ad447b16fbf66c5d131886a6cc277bcb7df86a20c78556f7ab580'
 'LocalAdminEnrollment.java'='2cff0786a5c7da1790d68e5c8bbecf65013b92f15c9637b1746c51937c38c83d'
 'LoopbackSetupServer.java'='d5996dc1674c6a24613e9253a5d1ae1ad0693ae441fa6e88846e3c571a6929d0'
 'PasswordAccount.java'='9f60e7a53a56d66e0b982949abccb2c7cab270bb05eb2fcfbbb9294097d26131'
 'Routes.java'='f52f6d6518622f86b5e8f4d242ffa9af4f260b11817aff98542c99d070967697'
 'StorePlayerPorts.java'='39ba55f6f210b9c0c788ee7691928adebf3716111d8814a9a548192e66385a91'
}
$handoff=Join-Path $PSScriptRoot 'c05-http'
foreach($key in $checks.Keys){
 $file=Join-Path $handoff $key
 if((Get-FileHash -LiteralPath $file).Hash -ine $checks[$key]){throw "Frozen backend SHA mismatch: $key"}
}
$src=Join-Path $base 'app\src\main\java\amp\http'
foreach($key in $checks.Keys){
 Copy-Item -LiteralPath (Join-Path $handoff $key) -Destination (Join-Path $src $key) -Force
}
'Copied six exact frozen backend members only to C05.'
$jdk='D:\Unity\Project\AndroidMediaPlayer\.build-tools\jdk17\jdk-17.0.21.1+2'
$sdk='D:\Unity\Project\AndroidMediaPlayer\.build-tools\android-sdk'
$q=Join-Path $PSScriptRoot 'guard-fixture'
$classes=Join-Path $q 'classes'
$null=New-Item -ItemType Directory -Force -Path $classes
$testfiles=(Get-ChildItem -LiteralPath $q -Recurse -Filter '*.java').FullName
$testfiles+=@((Join-Path $src 'LocalAdminEnrollment.java'),
 (Join-Path $src 'PasswordAccount.java'),
 (Join-Path $base 'app\src\main\java\io\github\linghanliu\player\V1LanConfig.java'))
& "$jdk\bin\javac.exe" -encoding UTF-8 --release 8 -d $classes @testfiles
if($LASTEXITCODE -ne 0){exit $LASTEXITCODE}
& "$jdk\bin\java.exe" -cp $classes io.github.linghanliu.player.GuardFixture $q
if($LASTEXITCODE -ne 0){exit $LASTEXITCODE}
$env:JAVA_HOME=$jdk
$env:ANDROID_HOME=$sdk
& (Join-Path $base 'gradlew.bat') -p $base --offline :app:assembleDebug
exit $LASTEXITCODE
