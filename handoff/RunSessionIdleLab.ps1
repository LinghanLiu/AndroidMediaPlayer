$ErrorActionPreference='Stop'
$d=$PSScriptRoot; $app=Split-Path -Parent $d; $j="$app\app\src\main\java"
$cache="$env:USERPROFILE\.gradle\caches\modules-2\files-2.1"
$g=(Get-ChildItem -LiteralPath "$cache\com.google.code.gson\gson\2.13.2" -Recurse -Filter 'gson-2.13.2.jar' -File | Select-Object -First 1).FullName
$h=(Get-ChildItem -LiteralPath "$cache\com.yanzhenjie.apache\httpcore\4.4.16" -Recurse -Filter '*.jar' -File | Select-Object -First 1).FullName
$jdk='D:\Unity\Project\AndroidMediaPlayer\.build-tools\jdk17\jdk-17.0.21.1+2\bin'
$classes=Join-Path $d 'classes'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$files=@('Routes','LanHttpServer','PasswordAccount','NativePasswordKdf' | ForEach-Object {"$j\amp\http\$_.java"})+
       @(Get-ChildItem -LiteralPath "$j\androidmediaplayer\playlist" -Filter '*.java' -File | Select-Object -ExpandProperty FullName)+@("$d\SessionIdleLab.java")
& "$jdk\javac.exe" -encoding UTF-8 --release 8 -cp "$g;$h" -d $classes @files
if($LASTEXITCODE -ne 0){exit $LASTEXITCODE}
$fixture=Join-Path ([IO.Path]::GetTempPath()) ('amp-session-idle-tls-'+[Guid]::NewGuid().ToString('n')+'.p12')
$password=[Guid]::NewGuid().ToString('n')
try{
  & "$jdk\keytool.exe" -genkeypair -alias test-cert -storetype PKCS12 -keystore $fixture -storepass $password -keyalg EC -groupname secp256r1 -validity 2 -dname 'CN=127.0.0.1' -ext 'SAN=IP:127.0.0.1' -ext 'EKU=serverAuth' -noprompt
  if($LASTEXITCODE -ne 0){exit $LASTEXITCODE}
  & "$jdk\java.exe" -cp "$classes;$g;$h" amp.http.SessionIdleLab $fixture $password | Tee-Object -FilePath "$d\session-idle-http-regression.log"
  exit $LASTEXITCODE
}finally{if (Test-Path -LiteralPath $fixture){Remove-Item -LiteralPath $fixture}}

