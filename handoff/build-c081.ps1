param([Parameter(Mandatory=$true)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ControlJsSha256)
$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $base
$tool='D:\Unity\Project\AndroidMediaPlayer\.build-tools'
$env:JAVA_HOME=Join-Path $tool 'jdk17\jdk-17.0.21.1+2'
$env:ANDROID_HOME=Join-Path $tool 'android-sdk'
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
$old='D:\Unity\Project\AndroidMediaPlayer-v1-http-c08\build\integration\AndroidMediaPlayer-V1-c08-stills-compact-6f21d8dbfa53.apk'
if((Get-FileHash -LiteralPath $old).Hash -ne '6f21d8dbfa537ca29df018b9effd5f7f61baef9d15da90a8b5b65eee621451fc'){throw 'Unexpected original C08 baseline'}
$js=Join-Path $PSScriptRoot 'c081-web\control.js'
if((Get-FileHash -LiteralPath $js).Hash -ne $ControlJsSha256){throw 'Frontend handoff digest mismatch'}
Copy-Item -LiteralPath $js -Destination (Join-Path $base 'app\src\main\assets\control.js') -Force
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
$oldCert=Signer $old
$newCert=Signer $apk
if($oldCert -ne $newCert){throw 'Original and update debug signer mismatch. DO NOT remove existing package or deploy.'}
$badging=& "$tools\aapt.exe" dump badging $apk
if($LASTEXITCODE -or $badging[0] -notmatch "name='io\.github\.linghanliu\.player\.v1httpc08' versionCode='10' versionName='1\.0\.0-v1-http-c08\.1'"){throw 'APK identity not an in-place v9>v10 upgrade'}
$badging|Select-String 'package:|sdkVersion:|targetSdkVersion:|native-code:'
Add-Type -AssemblyName System.IO.Compression.FileSystem
function Members([string]$p) {
 $zip=[IO.Compression.ZipFile]::OpenRead($p)
 $hashes=@{}
 try{foreach($e in $zip.Entries){if(!$e.Name){continue};$stream=$e.Open();try{$sha=[Security.Cryptography.SHA256]::Create();try{$hashes[$e.FullName]=[Convert]::ToHexString($sha.ComputeHash($stream)).ToLowerInvariant()}finally{$sha.Dispose()}}finally{$stream.Dispose()}}}finally{$zip.Dispose()}
 return $hashes
}
$prior=Members $old; $next=Members $apk
if($next['assets/control.js'] -ne $ControlJsSha256){throw 'APK control.js not the frozen handoff'}
$changed=@((@($prior.Keys)+@($next.Keys))|Sort-Object -Unique|Where-Object {$prior[$_] -ne $next[$_]})
$allowed=@('assets/control.js','AndroidManifest.xml','resources.arsc','META-INF/com/android/build/gradle/app-metadata.properties')
foreach($m in $changed){if($m -notin $allowed){throw "Unrelated APK member differs: $m"}}
if('AndroidManifest.xml' -notin $changed -or 'assets/control.js' -notin $changed){throw 'Expected manifest & JS deltas missing'}
$hash=(Get-FileHash -LiteralPath $apk).Hash.ToLowerInvariant()
$out=Join-Path $base 'build\integration'
New-Item -ItemType Directory -Path $out -Force|Out-Null
$p=Join-Path $out ('AndroidMediaPlayer-V1-c081-login-race-'+$hash.Substring(0,12)+'.apk')
if(!(Test-Path -LiteralPath $p)){Copy-Item -LiteralPath $apk -Destination $p}
if((Get-FileHash -LiteralPath $p).Hash -ne $hash){throw 'Frozen APK digest mismatch'}
[pscustomobject]@{APK=$p; SHA256=$hash; Bytes=(Get-Item -LiteralPath $p).Length; MatchingC08SignerSha256=$newCert; ChangedMembers=($changed -join ', '); ControlJsSha256=$ControlJsSha256}|Format-List