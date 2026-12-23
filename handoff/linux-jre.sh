set -eu
p=$(mktemp -d /tmp/amp-c21-jre-XXXXXX)
cd "$p"
if apt download openjdk-17-jre-headless; then
 dpkg-deb -x ./*.deb .
 ./usr/lib/jvm/java-17-openjdk-amd64/bin/java -version
 printf 'JRE=%s\n' "$p/usr/lib/jvm/java-17-openjdk-amd64/bin/java"
else
 curl -fLsS https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jre/hotspot/normal/eclipse -o ./eclipse.tar.gz
 tar xf ./eclipse.tar.gz
 find . -path '*/bin/java' -print
 printf 'RUNTIME_DIR=%s\n' "$p"
fi