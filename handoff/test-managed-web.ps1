param(
    [Parameter(Mandatory=$true)] [string] $JavaHome,
    [Parameter(Mandatory=$true)] [string] $AndroidSdk
)
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $bin = Join-Path $JavaHome 'bin'
    $androidJar = Join-Path $AndroidSdk 'platforms\android-36\android.jar'
    $app = (Resolve-Path 'app\build\intermediates\javac\debug\compileDebugJavaWithJavac\classes').Path
    $cache = Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1'
    $gson = (Get-ChildItem "$cache\com.google.code.gson" -Filter 'gson-2.13.2.jar' -Recurse | Select-Object -First 1).FullName
    $httpcore = (Get-ChildItem "$cache\com.yanzhenjie.apache" -Filter 'httpcore-4.4.16.jar' -Recurse | Select-Object -First 1).FullName
    $cp = "$app;$androidJar;$gson;$httpcore"
    $temp = Join-Path $PSScriptRoot ('fixture-' + [Guid]::NewGuid().ToString())
    New-Item -ItemType Directory -Path $temp | Out-Null
    $fixture = Join-Path $temp 'fixture.p12'
    try {
        & "$bin\keytool.exe" -genkeypair -alias fixture -keyalg RSA -keysize 2048 -dname 'CN=amp-c22-fixture.example' -ext 'SAN=dns:amp-c22-fixture.example,ip:192.168.77.11' -ext 'EKU=serverAuth' -storetype PKCS12 -keystore $fixture -storepass local-regression-fixture -validity 7
        if ($LASTEXITCODE -ne 0) { throw "Fixture generation failed." }
        & "$bin\javac.exe" -encoding UTF-8 -cp $cp -d $temp 'handoff\ManagedWebProof.java'
        if ($LASTEXITCODE -ne 0) { throw "Fixture compilation failed." }
        & "$bin\java.exe" -cp "$temp;$cp" io.github.linghanliu.player.ManagedWebProof $fixture | Tee-Object 'handoff\managed-web-offline.log'
        if ($LASTEXITCODE -ne 0) { throw "Managed web regression failed." }
    } finally {
        if (Test-Path -LiteralPath $fixture -PathType Leaf) { Remove-Item -LiteralPath $fixture }
    }
} finally { Pop-Location }
