"""Offline assertion of both C22.1 APK variants, not a reboot acceptance test."""
from pathlib import Path
import re
import subprocess
import sys
from zipfile import ZipFile

if len(sys.argv)!=4:
    raise SystemExit("usage: python test-home-manifests.py path-to-aapt normal.apk home.apk")
aapt, normal, home=sys.argv[1:]

def binary_manifest(path):
    command=[aapt,"dump","xmltree",path,"AndroidManifest.xml"]
    return subprocess.check_output(command).decode("utf-8",errors="replace")

def alias(text):
    matches=re.findall(r"(?m)^(\s*)E: activity-alias\b[^\n]*\n((?:(?!^\1E:).+\n)*)",text)
    return next(body for _,body in matches if "DedicatedPlayerHome" in body)

plain=binary_manifest(normal)
kiosk=binary_manifest(home)
for payload,enabled in ((plain,"0x0"),(kiosk,"0xffffffff")):
    section=alias(payload)
    assert re.search(r"android:enabled\([^\)]+\)=\(type 0x12\)"+enabled+r"\r?$",section,re.M)
    for attr in ('android.intent.action.MAIN','android.intent.category.HOME','android.intent.category.DEFAULT',
                 'android:targetActivity','io.github.linghanliu.player.PlayerActivity'):
        assert attr in section
    assert "android.intent.category.LAUNCHER" in payload and "android.intent.category.LEANBACK_LAUNCHER" in payload
    for undesired in ("RECEIVE_BOOT_COMPLETED","FOREGROUND_SERVICE","E: receiver","E: service","usesCleartextTraffic"):
        assert undesired not in payload
with ZipFile(normal) as a,ZipFile(home) as b:
    common=set(a.namelist())|set(b.namelist())
    content_diff={key for key in common if not key.startswith("META-INF/") and
                  (key not in a.namelist() or key not in b.namelist() or a.read(key)!=b.read(key))}
assert content_diff=={"AndroidManifest.xml"},content_diff
print("PASS disabled Home by default and explicit opt-in Home alias; normal TV launch retained; package payload changes only in manifest; no new boot or service privileges.")
