$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
$java=Join-Path $base 'app\src\main\java'
$assets=Join-Path $base 'app\src\main\assets'
$http=Join-Path $java 'amp\http'
$player=Join-Path $java 'io\github\linghanliu\player'
$hostCode=[IO.File]::ReadAllText((Join-Path $player 'V1HttpHost.java'))
$configCode=[IO.File]::ReadAllText((Join-Path $player 'V1LanConfig.java'))
$activityCode=[IO.File]::ReadAllText((Join-Path $player 'PlayerActivity.java'))
if (($hostCode+$configCode+$activityCode) -match 'LoopbackSetupServer|LocalAdminEnrollment|showNativeFirstSetup|Start Windows localhost first setup|8080|8081') {
 throw 'Wrong transport, asset or historical port in C06 Android wiring'
}
if ($hostCode -notmatch 'V1LanConfig\.create\("127\.0\.0\.1","127\.0\.0\.1",account,false\)' -or
    $hostCode -notmatch 'V1LanConfig\.readLanAccount\(context\)' -or
    $hostCode -notmatch 'V1LanConfig\.readLocalAccount\(context\)' -or
    $configCode -notmatch 'PORT=8082' -or
    $configCode -notmatch 'account\.usesFactoryPassword\(\)' -or
    $configCode -notmatch 'PasswordAccount\.localFactoryAccount\(\)') {
 throw 'Local and LAN authentication gates not wired as expected'
}
if ((Get-ChildItem -LiteralPath $assets -Filter 'setup*').Count -ne 0 -or
    (Get-ChildItem -LiteralPath $http -Filter '*Setup*').Count -ne 0) {throw 'Unexpected setup resource'}
$assetHashes=@{
 'control.js'='d41549cb8d4c104875722af1939be57f5e3684d3671a3a0cae104f1e5b4616e4'
}
foreach($f in Get-ChildItem -LiteralPath $assets -File){
 if($f.Extension -in '.js','.html' -and ([IO.File]::ReadAllText($f.FullName) -match '/setup/(session|password)|admin/admin')) {
  throw "C05 or built-in credentials leaked into normal web assets: $($f.Name)"
 }
 if($assetHashes.ContainsKey($f.Name) -and (Get-FileHash $f.FullName).Hash -ne $assetHashes[$f.Name]) {
  throw "Web asset digest mismatch: $($f.Name)"
 }
}
'C06 source PASS: Windows localhost 8082 only for default authentication; HTTPS custom gate; no forced-setup API or assets.'