$ErrorActionPreference='Stop'
$base=Split-Path $PSScriptRoot -Parent
if($base -ne 'D:\Unity\Project\AndroidMediaPlayer-v1-http-c04'){throw 'Wrong project'}
$zip=Join-Path $PSScriptRoot 'AMP-V1-c04-controls-candidate-02.zip'
$expected='91b70717abc496b7e5f43726f738ee2101860053cea3234ac6578d9625ede058'
if((Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash -ine $expected){throw 'Outer SHA256 mismatch'}
$stage=Join-Path $PSScriptRoot 'candidate-02'
if(Test-Path -LiteralPath $stage){throw 'Staging directory exists; inspect instead of overwriting'}
Expand-Archive -LiteralPath $zip -DestinationPath $stage
$items=[ordered]@{}
foreach($line in Get-Content -LiteralPath (Join-Path $stage 'SHA256SUMS')){
 if($line -match '^([a-fA-F0-9]{64})\s+(production/(?:java/(?:amp/http|androidmediaplayer/playlist)/[A-Za-z][A-Za-z0-9]*\.java|assets/[A-Za-z][A-Za-z0-9_.-]*\.(?:html|css|js)))$'){
    $h=$Matches[1];$r=$Matches[2]
    if($items.Contains($r)){throw 'Duplicate source in manifest'}
    $p=Join-Path $stage $r
    if((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -ine $h){throw "Member SHA256 mismatch: $r"}
    $items[$r]=$p
 }elseif($line.Trim()){throw 'Unexpected manifest member or malformed SHA256 line'}
}
if($items.Count -ne 12){throw "Expected 12 members; found $($items.Count)"}
foreach($r in $items.Keys){
 $dest=Join-Path $base ('app\src\main\' + $r.Substring('production/'.Length))
 $parent=Split-Path -Parent $dest
 if(!(Test-Path -LiteralPath $parent)){$null=New-Item -ItemType Directory -Path $parent -Force}
 Copy-Item -LiteralPath $items[$r] -Destination $dest -Force
}
"verified and staged $($items.Count) source/asset members"
