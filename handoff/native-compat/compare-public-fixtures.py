"""Functional compatibility of established PBKDF2 implementations on synthetic public values only."""
from pathlib import Path
import base64, subprocess, tempfile
root=Path(__file__).resolve().parent
jdk=Path(r"D:\Unity\Project\AndroidMediaPlayer\.build-tools\jdk17\jdk-17.0.21.1+2\bin")
openssl=r"D:\msys64\clang64\bin\openssl.exe"
fixtures=["synthetic_ascii_2026!", "synthetic_中文_密码_2026","synthetic_🔓_2026!",
          "synthetic_café_2026!","synthetic_cafe\u0301_2026!",
          "synthetic_public_fixture_len_crossing_block_abcdefghijklmnopqrstuvwxyz_0123456789"]
salt=bytes(3*i+1 for i in range(16))
out=[]
with tempfile.TemporaryDirectory() as path:
    subprocess.run([jdk/"javac.exe","-encoding","UTF-8","-d",path,root/"PbkdfCompat.java"],check=True)
    lines=subprocess.check_output([jdk/"java.exe","-cp",path,"PbkdfCompat"],text=True).splitlines()
    for i,value in enumerate(fixtures):
        n,jca=lines[i].split(":",1)
        assert int(n)==i
        raw=subprocess.check_output([openssl,"kdf","-keylen","32","-kdfopt","digest:SHA256","-kdfopt",
              "hexpass:"+value.encode("utf-8").hex(),"-kdfopt","hexsalt:"+salt.hex(),"-kdfopt","iter:600000","PBKDF2"],text=True)
        reference=bytes.fromhex(raw.strip().replace(":",""))
        assert reference==base64.b64decode(jca),(i,"Mismatch")
        out.append(reference)
        print("Matched synthetic public vector",i)
assert out[3]!=out[4], "Unicode must not be normalized implicitly"
print("Windows JCA vs established OpenSSL PBKDF2: 6/6 compatible; no Android target performance measured.")