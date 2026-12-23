set -eu
t=/mnt/d/Unity/Project/AndroidMediaPlayer-v1-http-c21/handoff/settings-http-jvm
work=$(mktemp -d /tmp/amp-c21-http-XXXXXX)
cd "$work"
curl -fLsS https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jre/hotspot/normal/eclipse -o ./eclipse.tar.gz
tar xf ./eclipse.tar.gz
java=$(find "$work" -path '*/bin/java' -type f | head -1)
"$java" -cp "$t/oldclasses" LegacyC204Seed "$work/legacy"
"$java" -cp "$t/classes:$t/gson-2.13.2.jar:$t/httpcore-4.4.16.jar" ActualSettingsHttp "$work/legacy" "$work"