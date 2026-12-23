$ErrorActionPreference='Stop'
$a='D:\Software\scrcpy-win64-v3.1\adb.exe'
$s='192.168.77.11:5555'
$pkg='io.github.linghanliu.player.v1iphttpslab'
$fixture=Get-Content -LiteralPath (Join-Path $PSScriptRoot 'temporary-fixture\secrets.json') -Raw | ConvertFrom-Json
$xml="/data/local/tmp/amp-ip-lab-$PID.xml"
function ReadUi {
    for($i=0;$i -lt 3;$i++){
        & $a -s $s shell uiautomator dump $xml | Out-Null
        try { return [xml]((& $a -s $s shell cat $xml) -join '') } catch { Start-Sleep -Milliseconds 200 }
    }
    throw 'No live UI tree'
}
function TapNode($node) {
    if(!$node -or $node.bounds -notmatch '\[(\d+),(\d+)\]\[(\d+),(\d+)\]'){throw 'No expected touch target'}
    & $a -s $s shell input tap ([int](([int]$Matches[1]+[int]$Matches[3])/2)) ([int](([int]$Matches[2]+[int]$Matches[4])/2)) | Out-Null
}
function TapText([string]$label) {
    $u=ReadUi
    $target=$u.SelectNodes('//*[@text]') | Where-Object {$_.text -ceq $label} | Select-Object -First 1
    if(!$target){throw ('Missing expected control '+$label)}
    TapNode $target
}
function EnterFields([string[]]$values) {
    $u=ReadUi
    $fields=@($u.SelectNodes('//*[@class="android.widget.EditText"]'))
    if($fields.Count -ne $values.Count -or (@($fields | Where-Object {$_.package -ne $pkg}).Count -gt 0)){throw 'Unexpected edit fields outside isolated app'}
    for($i=0;$i -lt $fields.Count;$i++){
        TapNode $fields[$i]
        & $a -s $s shell input text $values[$i] | Out-Null
        if($LASTEXITCODE -ne 0){throw 'Isolated field entry failed'}
    }
    & $a -s $s shell input keyevent KEYCODE_BACK | Out-Null
}
