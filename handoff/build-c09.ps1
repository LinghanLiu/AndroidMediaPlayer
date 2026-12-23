param([Parameter(Mandatory=$true)][string]$WebShaManifest)
$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $base
$tool='D:\Unity\Project\AndroidMediaPlayer\.build-tools'
$env:JAVA_HOME=Join-Path $tool 'jdk17\jdk-17.0.21.1+2'
$env:ANDROID_HOME=Join-Path $tool 'android-sdk'
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
$old='D:\Unity\Project\AndroidMediaPlayer-v1-http-c081\build\integration\AndroidMediaPlayer-V1-c081-login-race-db0ecbb92386.apk'
$baseSha='db0ecbb92386a7155eaf0374f6ed6f105e97299c7dc3d485b71c94fbb29e1dc8'
if((Get-FileHash -LiteralPath $old).Hash -ne $baseSha){throw 'Unexpected immutable C08.1 APK'}
$expected=@('index.html','playlist.html','library.html','control.css','control.js')
$assets=Get-Content -LiteralPath $WebShaManifest -Raw | ConvertFrom-Json -AsHashtable
if($assets.Count -ne $expected.Count -or @($assets.Keys|Where-Object {$_ -cnotin $expected}).Count){throw 'Unexpected handoff members'}
foreach($name in $expected){
 $source=Join-Path $PSScriptRoot ('c09-web\'+$name)
 if($assets[$name] -notmatch '^[0-9a-fA-F]{64}$' -or !(Test-Path -LiteralPath $source) -or (Get-FileHash -LiteralPath $source).Hash -ne $assets[$name]){throw "C09 Web SHA mismatch: $name"}
}
foreach($name in $expected){Copy-Item -LiteralPath (Join-Path $PSScriptRoot ('c09-web\'+$name)) -Destination (Join-Path $base 'app\src\main\assets') -Force}
& .\gradlew.bat --offline --console=plain assembleDebug
if($LASTEXITCODE){throw "Gradle failed: $LASTEXITCODE"}
$apk=Join-Path $base 'app\build\outputs\apk\debug\app-debug.apk'
$tools=Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
function Signer([string]$p){
 $data=& "$tools\apksigner.bat" verify --verbose --print-certs "$p"
 if($LASTEXITCODE -or -not ($data -match 'Verified using v2 scheme \(APK Signature Scheme v2\): true')){throw "APK not v2 verified: $p"}
 $m=@($data|Select-String 'Signer #1 certificate SHA-256 digest: ([0-9a-f]+)$')
 if($m.Count -ne 1){throw "Unexpected signer output: $p"}
 return $m[0].Matches[0].Groups[1].Value
}
$oldCert=Signer $old; $newCert=Signer $apk
if($newCert -ne $oldCert -or $newCert -ne '32cd501cff32a27959999e08a2260c6fff0d1bd8b27c54cfb6fd0279df374f08'){
 throw 'In-place app signer mismatch: do not uninstall existing app.'
}
$badging=& "$tools\aapt.exe" dump badging $apk
if($LASTEXITCODE -or $badging[0] -notmatch "name='io\.github\.linghanliu\.player\.v1httpc08' versionCode='11' versionName='1\.0\.0-v1-http-c09'"){
 throw 'APK identity is not a same-application v10→v11 update'
}
$badging|Select-String 'package:|sdkVersion:|targetSdkVersion:|native-code:'
Add-Type -AssemblyName System.IO.Compression.FileSystem
function Members([string]$p) {
 $zip=[IO.Compression.ZipFile]::OpenRead($p); $hashes=@{}
 try{foreach($e in $zip.Entries){if(!$e.Name){continue};$stream=$e.Open();try{$sha=[Security.Cryptography.SHA256]::Create();try{$hashes[$e.FullName]=[Convert]::ToHexString($sha.ComputeHash($stream)).ToLowerInvariant()}finally{$sha.Dispose()}}finally{$stream.Dispose()}}}finally{$zip.Dispose()}
 return $hashes
}
$prior=Members $old; $next=Members $apk
foreach($name in $expected){if($next['assets/'+$name] -ne $assets[$name]){throw "APK asset SHA mismatch: $name"}}
$changed=@((@($prior.Keys)+@($next.Keys))|Sort-Object -Unique|Where-Object {$prior[$_] -ne $next[$_]})
$allowed=@('AndroidManifest.xml','resources.arsc')+@($expected|ForEach-Object {'assets/'+$_})
foreach($m in $changed){if($m -notin $allowed){throw "Unrelated payload differs: $m"}}
if('AndroidManifest.xml' -notin $changed){throw 'No manifest version bump'}
$sha=(Get-FileHash -LiteralPath $apk).Hash.ToLowerInvariant()
$out=Join-Path $base 'build\integration'
New-Item -ItemType Directory -Path $out -Force|Out-Null
$target=Join-Path $out ('AndroidMediaPlayer-V1-c09-sameapp-'+$sha.Substring(0,12)+'.apk')
if(!(Test-Path -LiteralPath $target)){Copy-Item -LiteralPath $apk -Destination $target}
if((Get-FileHash -LiteralPath $target).Hash -ne $sha){throw 'Frozen digest mismatch'}
[pscustomobject]@{APK=$target; SHA256=$sha; Bytes=(Get-Item -LiteralPath $target).Length; SignerSHA256=$newCert; ChangedMembers=($changed -join ', '); ControlJsSha256=$assets['control.js']}|Format-List