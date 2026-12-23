$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
$main=Join-Path $base 'app\src\main'
$java=Join-Path $main 'java'
$sources=Get-ChildItem -LiteralPath $java -Recurse -Filter '*.java'
$activity=Get-Content -LiteralPath (Join-Path $java 'io\github\linghanliu\player\PlayerActivity.java') -Raw -Encoding UTF8
$hostSrc=Get-Content -LiteralPath (Join-Path $java 'io\github\linghanliu\player\V1HttpHost.java') -Raw -Encoding UTF8
if ($activity -match 'showNativeFirstSetup|Set up on this Android device|Factory password|finishNativeSetup|LocalAdminEnrollment') {
 throw 'Factory credential UI or native caller appeared in the Android Activity'
}
if ($activity -notmatch 'choices=\{"Start Windows localhost first setup","Stop the setup listener"\}') {
 throw 'Fresh-account native UI no longer consists solely of the launcher and stop controls'
}
if ($hostSrc -match 'finishNativeSetup|LocalAdminEnrollment\.Permit|enrollment\.(begin|finish)\(') {
 throw 'Native host can directly accept the factory credential'
}
if ($hostSrc -notmatch 'new LoopbackSetupServer' -or $hostSrc -notmatch 'V1LanConfig\.commitFirstAccount') {
 throw 'Dedicated loopback startup/commit was not wired'
}
$factoryCalls=$sources | Select-String -Pattern 'enrollment\.(begin|finish)\('
if (@($factoryCalls).Count -ne 2 -or @($factoryCalls | Where-Object {$_.Filename -ne 'LoopbackSetupServer.java'}).Count) {
 throw 'Factory enrollment calls are not exclusive to LoopbackSetupServer'
}
$regular=@('index.html','playlist.html','library.html','control.js','control.css')
foreach($n in $regular){
 if((Get-Content -LiteralPath (Join-Path $main ('assets\'+$n)) -Raw -Encoding UTF8) -match '/setup/session|/setup/password|admin/admin|Factory password'){
  throw "Regular web asset leaked factory startup behavior: $n"
 }
}
"C05 regression PASS: native only open/stop menu, original factory user/password accepted only by LoopbackSetupServer, no normal-web factory hints."
"Factory caller files and lines:"
$factoryCalls | ForEach-Object {"$($_.Filename):$($_.LineNumber)"}
