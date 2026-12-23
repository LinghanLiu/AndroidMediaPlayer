$ErrorActionPreference='Stop'
$root=$PSScriptRoot
$ndk='D:\Unity\Editor\2022.3.58f1\Editor\Data\PlaybackEngines\AndroidPlayer\NDK\toolchains\llvm\prebuilt\windows-x86_64'
$ssl=Join-Path (Split-Path $root -Parent) 'openssl-source\openssl-3.5.10'
$archive=Join-Path $ssl 'libcrypto.a'
if(!(Test-Path -LiteralPath $archive)){throw 'Verified OpenSSL Android archive has not finished building'}
$stage=Join-Path $root 'android-arm64'; New-Item -ItemType Directory -Path $stage -Force | Out-Null
$so=Join-Path $stage 'libamp_password_native.so'
$flags=@('--target=aarch64-linux-android26',"--sysroot=$ndk\sysroot",'-O2','-g0','-fPIC','-fvisibility=hidden','-Wall','-Wextra','-Werror','-shared','-I',"$ssl\include",(Join-Path $root 'amp_password_native.c'),$archive,"-Wl,--version-script=$root\jni.exports",'-Wl,--exclude-libs,ALL','-Wl,--no-undefined','-Wl,-z,relro,-z,now','-Wl,-z,max-page-size=16384','-ldl','-o',$so)
& "$ndk\bin\clang.exe" @flags
if($LASTEXITCODE){throw 'Android ARM64 bridge link failed'}
$readelf=Join-Path $ndk 'bin\llvm-readelf.exe'
$result=& $readelf -h -d -W --dyn-syms $so
if($LASTEXITCODE -or -not ($result -match 'Machine:\s*AArch64')){throw 'Not an Android AArch64 shared object'}
if($result -match 'NEEDED.*\[libcrypto\.so' -or -not ($result -match 'JNI_OnLoad')){
 throw 'Unexpected private crypto dependency or missing JNI entry'
}
$result|Select-String 'Machine:|NEEDED|JNI_OnLoad'
& $readelf -l -W $so|Select-String 'LOAD'
(Get-FileHash -LiteralPath $so -Algorithm SHA256)|Format-List