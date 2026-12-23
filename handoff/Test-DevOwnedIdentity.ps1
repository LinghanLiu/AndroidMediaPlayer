$ErrorActionPreference='Stop'
$base='D:\Unity\Project\AndroidMediaPlayer\.build-tools'
$bin="$base\jdk17\jdk-17.0.21.1+2\bin"
$androidJar="$base\android-sdk\platforms\android-36\android.jar"
$root=Split-Path -Parent $PSScriptRoot
$classes=(Resolve-Path "$root\app\build\intermediates\javac\debug\compileDebugJavaWithJavac\classes").Path
$cache=Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1'
$gson=(Get-ChildItem "$cache\com.google.code.gson" -Filter 'gson-2.13.2.jar' -Recurse | Select-Object -First 1).FullName
$httpcore=(Get-ChildItem "$cache\com.yanzhenjie.apache" -Filter 'httpcore-4.4.16.jar' -Recurse | Select-Object -First 1).FullName
$bc=(Get-ChildItem "$cache\org.bouncycastle" -Filter '*1.79.jar' -Recurse -File | Select-Object -ExpandProperty FullName) -join ';'
$cp="$classes;$androidJar;$gson;$httpcore;$bc"
$out=Join-Path $root 'build\dev-owned-identity-test'
New-Item -ItemType Directory -Force -Path $out | Out-Null
& "$bin\javac.exe" -encoding UTF-8 -cp $cp -d $out (Join-Path $PSScriptRoot 'DevOwnedIdentityHostLab.java')
if($LASTEXITCODE -ne 0){exit $LASTEXITCODE}
& "$bin\java.exe" -cp "$out;$cp" io.github.linghanliu.player.DevOwnedIdentityHostLab
exit $LASTEXITCODE
