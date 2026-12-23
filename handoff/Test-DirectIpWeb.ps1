$ErrorActionPreference='Stop'
$homeDir='D:\Unity\Project\AndroidMediaPlayer\.build-tools'
$j="$homeDir\jdk17\jdk-17.0.21.1+2\bin"
$androidJar="$homeDir\android-sdk\platforms\android-36\android.jar"
$app=Split-Path -Parent $PSScriptRoot
$classes=(Resolve-Path "$app\app\build\intermediates\javac\debug\compileDebugJavaWithJavac\classes").Path
$cache=Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1'
$gson=(Get-ChildItem "$cache\com.google.code.gson" -Filter 'gson-2.13.2.jar' -Recurse | Select-Object -First 1).FullName
$httpcore=(Get-ChildItem "$cache\com.yanzhenjie.apache" -Filter 'httpcore-4.4.16.jar' -Recurse | Select-Object -First 1).FullName
$cp="$classes;$androidJar;$gson;$httpcore"
$out=Join-Path ([IO.Path]::GetTempPath()) ('amp-ip-fixture-'+[Guid]::NewGuid().ToString('n'))
New-Item -ItemType Directory -Path $out | Out-Null
$secret=[Guid]::NewGuid().ToString('n')
$ca=Join-Path $out 'root.p12'
$cacert=Join-Path $out 'root.der'
$positive=Join-Path $out 'positive.p12'
$negative=Join-Path $out 'negative.p12'
function Run-KeyTool([string[]] $Command){
   & "$j\keytool.exe" @Command
   if ($LASTEXITCODE -ne 0){throw "keytool fixture failed."}
}
try {
  Run-KeyTool @('-genkeypair','-alias','fixture-ca','-keyalg','EC','-groupname','secp256r1','-dname','CN=In-memory direct-IP fixture root','-ext','bc=ca:true','-ext','ku=keyCertSign,cRLSign','-storetype','PKCS12','-keystore',$ca,'-storepass',$secret,'-validity','2')
  Run-KeyTool @('-exportcert','-alias','fixture-ca','-keystore',$ca,'-storepass',$secret,'-file',$cacert)
  foreach($leaf in @(@($positive,'san=ip:192.168.34.31,dns:amp-c22-fixture.example'),@($negative,'san=dns:192.168.34.31,dns:amp-c22-fixture.example'))){
    $p12=$leaf[0];$san=$leaf[1];$csr=$p12+'.csr';$signed=$p12+'.cer'
    Run-KeyTool @('-genkeypair','-alias','leaf','-keyalg','EC','-groupname','secp256r1','-dname','CN=192.168.34.31','-storetype','PKCS12','-keystore',$p12,'-storepass',$secret,'-validity','2')
    Run-KeyTool @('-certreq','-alias','leaf','-keystore',$p12,'-storepass',$secret,'-file',$csr)
    Run-KeyTool @('-gencert','-alias','fixture-ca','-keystore',$ca,'-storepass',$secret,'-infile',$csr,'-outfile',$signed,'-validity','2','-ext',$san,'-ext','eku=serverAuth','-ext','ku=digitalSignature')
    Run-KeyTool @('-importcert','-alias','fixture-ca','-keystore',$p12,'-storepass',$secret,'-file',$cacert,'-noprompt')
    Run-KeyTool @('-importcert','-alias','leaf','-keystore',$p12,'-storepass',$secret,'-file',$signed)
  }
  & "$j\javac.exe" -encoding UTF-8 -cp $cp -d $out (Join-Path $PSScriptRoot 'DirectIpWebProof.java')
  if ($LASTEXITCODE -ne 0){throw "test compilation failed."}
  & "$j\java.exe" -cp "$out;$cp" io.github.linghanliu.player.DirectIpWebProof $positive $negative $ca $secret | Tee-Object -FilePath (Join-Path $PSScriptRoot 'direct-ip-web.log')
  if ($LASTEXITCODE -ne 0){throw "Direct-IP HTTPS regression failed."}
} finally {
   $fixture=(Resolve-Path -LiteralPath $out).Path
   if ($fixture -eq $out -and $fixture.StartsWith((Join-Path ([IO.Path]::GetTempPath()) 'amp-ip-fixture-'),[StringComparison]::OrdinalIgnoreCase)){
     Remove-Item -LiteralPath $fixture -Recurse -Force
   }
}

