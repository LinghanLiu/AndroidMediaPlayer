param([Parameter(Mandatory=$true)][string]$DiagnosticsShaManifest)
$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $base
$r=Split-Path $base -Parent
$p=Join-Path $r 'AndroidMediaPlayer\.build-tools'
$env:JAVA_HOME=Join-Path $p 'jdk17\jdk-17.0.21.1+2'
$env:ANDROID_HOME=Join-Path $p 'android-sdk'
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
$normal=Join-Path $r 'AndroidMediaPlayer-v1-http-c09\build\integration\AndroidMediaPlayer-V1-c09-sameapp-b05eb29a3902.apk'
$prior=Join-Path $r 'AndroidMediaPlayer-v1-http-c081\build\integration\AndroidMediaPlayer-V1-c081-login-race-db0ecbb92386.apk'
if((Get-FileHash -LiteralPath $normal).Hash -ne 'b05eb29a3902c36c4aad3b38eb2b9ff8c498f58ce4b83edfbe363d7a8a5e59d7' -or
   (Get-FileHash -LiteralPath $prior).Hash -ne 'db0ecbb92386a7155eaf0374f6ed6f105e97299c7dc3d485b71c94fbb29e1dc8'){throw 'Unexpected baseline'}
$auth=Get-Content -LiteralPath $DiagnosticsShaManifest -Raw|ConvertFrom-Json -AsHashtable
$expected=@('LanHttpServer.java','Routes.java','PasswordAccount.java','StorePlayerPorts.java','AuthDiagnostics.java')
if($auth.Count -ne 5 -or @($auth.Keys|Where-Object {$_ -cnotin $expected}).Count){throw 'Unexpected diagnostic files'}
$source=Join-Path $base 'app\src\main'
foreach($name in $expected){
 $file=Join-Path $PSScriptRoot ('c09d-http\'+$name)
 if($auth[$name] -notmatch '^[a-fA-F0-9]{64}$' -or !(Test-Path -LiteralPath $file) -or (Get-FileHash -LiteralPath $file).Hash -ne $auth[$name]){throw "Diagnostic source SHA mismatch: $name"}
}
foreach($name in $expected){Copy-Item -LiteralPath (Join-Path $PSScriptRoot ('c09d-http\'+$name)) -Destination (Join-Path $source 'java\amp\http') -Force}
$reference=Join-Path $r 'AndroidMediaPlayer-v1-http-c09\app\src\main'
$javaAllowed=@('java\io\github\linghanliu\player\PlayerActivity.java','java\io\github\linghanliu\player\V1HttpHost.java')+@($expected|ForEach-Object {'java\amp\http\'+$_})
foreach($f in Get-ChildItem -LiteralPath $source -File -Recurse){
 $relative=$f.FullName.Substring($source.Length+1)
 $old=Join-Path $reference $relative
 if((-not (Test-Path -LiteralPath $old) -or (Get-FileHash $old).Hash -ne (Get-FileHash $f.FullName).Hash) -and $relative -notin $javaAllowed){
  throw "Non-diagnostic source delta: $relative"
 }
}
& .\gradlew.bat --offline --console=plain assembleDebug
if($LASTEXITCODE){throw "Gradle failed: $LASTEXITCODE"}
$apk=Join-Path $base 'app\build\outputs\apk\debug\app-debug.apk'
$t=Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
function Sign([string]$f) {
 $d=& "$t\apksigner.bat" verify --verbose --print-certs $f
 if($LASTEXITCODE -or -not ($d -match 'Verified using v2 scheme \(APK Signature Scheme v2\): true')){throw 'APK signature failed'}
 $m=@($d|Select-String 'Signer #1 certificate SHA-256 digest: ([0-9a-f]+)$')
 if($m.Count -ne 1){throw 'Unexpected APK cert list'}
 return $m[0].Matches[0].Groups[1].Value
}
$signer=Sign $apk
if($signer -ne (Sign $prior) -or $signer -ne (Sign $normal)){throw 'Unexpected signer; do not uninstall to upgrade'}
$badging=& "$t\aapt.exe" dump badging $apk
if($LASTEXITCODE -or $badging[0] -notmatch "name='io\.github\.linghanliu\.player\.v1httpc08' versionCode='12' versionName='1\.0\.0-v1-http-c09d'"){
 throw 'Unexpected applicationId or package version'
}
$badging|Select-String 'package:|sdkVersion:|targetSdkVersion:|native-code:'
Add-Type -AssemblyName System.IO.Compression.FileSystem
function Members([string]$f) {
 $map=@{};$zip=[IO.Compression.ZipFile]::OpenRead($f)
 try {
  foreach($e in $zip.Entries){
   if(!$e.Name){continue}
   $s=$e.Open();$sha=[Security.Cryptography.SHA256]::Create()
   try{$map[$e.FullName]=[Convert]::ToHexString($sha.ComputeHash($s)).ToLowerInvariant()}
   finally{$s.Dispose();$sha.Dispose()}
  }
 }finally{$zip.Dispose()}
 return $map
}
$o=Members $normal; $n=Members $apk
$changed=@((@($o.Keys)+@($n.Keys))|Sort-Object -Unique|Where-Object {$o[$_] -ne $n[$_]})
if(@($changed | Where-Object {$_ -notmatch '^(AndroidManifest\.xml|classes[0-9]*\.dex)$'}).Count){throw "Unexpected non-diagnostic packaged delta: $changed"}
$h=(Get-FileHash $apk).Hash.ToLowerInvariant()
$out=Join-Path $base 'build\integration';New-Item -ItemType Directory -Path $out -Force|Out-Null
$f=Join-Path $out ('AndroidMediaPlayer-V1-c09d-auth-phase-'+$h.Substring(0,12)+'.apk')
if(!(Test-Path -LiteralPath $f)){Copy-Item -LiteralPath $apk -Destination $f}
if((Get-FileHash -LiteralPath $f).Hash -ne $h){throw 'Immutable APK digest verification failed'}
[pscustomobject]@{APK=$f;SHA256=$h;Bytes=(Get-Item $f).Length;Signer=$signer;ChangedMembers=($changed -join ', ')}|Format-List