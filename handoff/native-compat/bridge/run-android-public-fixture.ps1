param([switch]$ExecuteApprovedIdleBox,[switch]$AndroidReferenceOnce)
$ErrorActionPreference='Stop'
$adb='D:\Software\scrcpy-win64-v3.1\adb.exe'
$box='192.168.77.11:5555'
$so=Join-Path $PSScriptRoot 'android-arm64\libamp_password_native.so'
$jar=Join-Path $PSScriptRoot 'android-fixture\c09-native-public-fixtures.jar'
$manifest=Join-Path $PSScriptRoot 'android-fixture\frozen-fixture-sha.json'
if(!($ExecuteApprovedIdleBox.IsPresent)){
 'Dry-run. Requires a separate confirmed idle X98K test window. No ADB, app, account or network requests.'
 return
}
$m=Get-Content -LiteralPath $manifest -Raw|ConvertFrom-Json
$shaSo=(Get-FileHash -LiteralPath $so).Hash.ToLowerInvariant()
$shaJar=(Get-FileHash -LiteralPath $jar).Hash.ToLowerInvariant()
if($shaSo -ne $m.arm64LibrarySha256 -or $shaJar -ne $m.publicFixtureJarSha256){throw 'Public probe artifact SHA does not match manifest'}
$id=[Guid]::NewGuid().ToString('N')
$dir="/data/local/tmp/amp-public-verify-$id"
if($dir -notmatch '^/data/local/tmp/amp-public-verify-[0-9a-f]{32}$'){throw 'Unsafe probe directory'}
& $adb -s $box shell "umask 077; mkdir $dir"
if($LASTEXITCODE){throw 'Could not create isolated shell-owned temp; stop without other paths'}
try {
 & $adb -s $box push $jar "$dir/fixtures.jar"
 if($LASTEXITCODE){throw 'Public DEX transfer failed'}
 & $adb -s $box push $so "$dir/libamp_password_native.so"
 if($LASTEXITCODE){throw 'Public JNI transfer failed'}
 & $adb -s $box shell "chmod 400 $dir/fixtures.jar $dir/libamp_password_native.so"
 if($LASTEXITCODE){throw 'Owned fixture files could not be marked read-only'}
 $hashes=& $adb -s $box shell "sha256sum $dir/fixtures.jar $dir/libamp_password_native.so"
 if($LASTEXITCODE -or -not ($hashes -match "^$shaSo\s") -or -not ($hashes -match "^$shaJar\s")){throw 'Box transfer bytes mismatch'}
 $time=if($AndroidReferenceOnce){28}else{8}
 $extra=if($AndroidReferenceOnce){' android-reference-once'}else{''}
 "Starting one standalone Android shell process, capped $time seconds, no app or web access."
 & $adb -s $box shell "CLASSPATH=$dir/fixtures.jar timeout $time /system/bin/app_process -Djava.library.path=$dir /system/bin amp.http.NativeDeviceFixture$extra"
 if($LASTEXITCODE){throw 'Native fixture could not complete under standard shell policy; no alternate permission attempted'}
} finally {
 & $adb -s $box shell "rm -f $dir/fixtures.jar $dir/libamp_password_native.so; rmdir $dir"
 if($LASTEXITCODE){Write-Warning 'Sandbox directory cleanup reported an error; inspect only the exact owned temp directory.'}
 else{'Removed both exact shell-only files and the owned empty temp directory.'}
}