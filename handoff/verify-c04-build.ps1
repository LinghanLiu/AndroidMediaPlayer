param([switch]$Freeze)
$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
$apk=Join-Path $base 'app\build\outputs\apk\debug\app-debug.apk'
$jdk='D:\Unity\Project\AndroidMediaPlayer\.build-tools\jdk17\jdk-17.0.21.1+2'
$sdk='D:\Unity\Project\AndroidMediaPlayer\.build-tools\android-sdk'
$env:JAVA_HOME=$jdk
$tools=Join-Path $sdk 'build-tools\35.0.0'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$z=[IO.Compression.ZipFile]::OpenRead($apk)
$old=[IO.Compression.ZipFile]::OpenRead('D:\Unity\Project\AndroidMediaPlayer-v1-http-c03-tls\build\integration\AndroidMediaPlayer-V1-c03-tls-58f074de9866.apk')
$sha=[Security.Cryptography.SHA256]::Create()
function EntrySha($e) {
 if($null -eq $e) {throw 'Expected ZIP member is missing'}
 $input=$e.Open()
 try {[BitConverter]::ToString($sha.ComputeHash($input)).Replace('-','')}
 finally {$input.Dispose()}
}
try {
 $wanted=if($Freeze){'ad55b10304407ba7784296343118d79bba9c15b99f70e4ffcdfce3d48091e5b6'}else{(Get-FileHash -LiteralPath (Join-Path $base 'handoff\candidate-02\production\assets\control.js')).Hash}
 if((EntrySha $z.GetEntry('assets/control.js')) -ine $wanted) {throw 'Packaged control.js is not expected revision'}
 foreach($name in 'control.css','index.html','playlist.html','library.html'){
   $actual=EntrySha $z.GetEntry('assets/'+$name)
   if($actual -ine (Get-FileHash -LiteralPath (Join-Path $base ('handoff\candidate-02\production\assets\'+$name))).Hash){throw "Packaged web member SHA mismatch: $name"}
 }
 foreach($name in 'libijkffmpeg.so','libijkplayer.so','libijksdl.so'){
   $path='lib/arm64-v8a/'+$name
   if((EntrySha $z.GetEntry($path)) -ine (EntrySha $old.GetEntry($path))){throw "Native member SHA mismatch: $name"}
 }
 $hit=$false
 foreach($e in $z.Entries | Where-Object {$_.FullName -match '^classes[0-9]*\.dex$'}){
   $stream=$e.Open(); $memory=[IO.MemoryStream]::new()
   try{
     $stream.CopyTo($memory)
     $s=[Text.Encoding]::ASCII.GetString($memory.ToArray())
     if($s.Contains('Landroid/view/PixelCopy;') -and $s.Contains('Lio/github/linghanliu/player/V1SurfacePreview;')){$hit=$true}
   }finally{$stream.Dispose();$memory.Dispose()}
 }
 if(!$hit){throw 'Expected actual Android PixelCopy reference not found in DEX'}
 "Packaged PixelCopy DEX reference: present"
 "Packaged web hashes and baseline IJK SO hashes: matched"
 "Packaged certificate files: $(@($z.Entries | Where-Object {$_.FullName -match '\.(p12|pfx|jks|pem|cer|crt)$'}).Count)"
} finally {$z.Dispose();$old.Dispose();$sha.Dispose()}
& (Join-Path $tools 'aapt.exe') dump badging $apk | Select-String '^(package|sdkVersion|targetSdkVersion|launchable-activity|native-code|uses-permission):'
if($LASTEXITCODE -ne 0){throw 'aapt manifest verification failed'}
& (Join-Path $tools 'apksigner.bat') verify --verbose $apk
if($LASTEXITCODE -ne 0){throw 'apksigner verification failed'}
if($Freeze){
 $hash=(Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
 $dir=Join-Path $base 'build\integration'
 if(!(Test-Path -LiteralPath $dir)){$null=New-Item -ItemType Directory -Path $dir}
 $out=Join-Path $dir ('AndroidMediaPlayer-V1-c04-controls-'+$hash.Substring(0,12)+'.apk')
 if(Test-Path -LiteralPath $out){throw 'Final package already exists; freeze will not overwrite'}
 Copy-Item -LiteralPath $apk -Destination $out
 if((Get-FileHash -LiteralPath $out -Algorithm SHA256).Hash -ine $hash){throw 'Immutable copy hash mismatch'}
 "APK: $out"
 "SHA256: $hash"
 "Bytes: $((Get-Item -LiteralPath $out).Length)"
}
