#!/bin/bash
# Builds volume-tile.apk with Ubuntu's Android packages (aapt, dalvik-exchange, apksigner, zipalign).
set -e
cd "$(dirname "$0")"
AJAR=/usr/lib/android-sdk/platforms/android-23/android.jar
rm -rf build && mkdir -p build/stubs build/classes
javac --release 8 -nowarn -d build/stubs -cp "$AJAR" $(find stubs -name '*.java')
javac --release 8 -nowarn -d build/classes -cp "$AJAR:build/stubs" $(find src -name '*.java')
dalvik-exchange --dex --min-sdk-version=24 --output=build/classes.dex build/classes
aapt package -f -M AndroidManifest.xml -S res -I "$AJAR" -F build/unsigned.apk
(cd build && aapt add unsigned.apk classes.dex >/dev/null)
zipalign -f 4 build/unsigned.apk build/aligned.apk
KS=$HOME/.a7z-volumetile.keystore
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass a7zvolume -keypass a7zvolume \
    -alias tile -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=a7z volume tile" >/dev/null 2>&1
apksigner sign --ks "$KS" --ks-pass pass:a7zvolume --out volume-tile.apk build/aligned.apk
apksigner verify volume-tile.apk && ls -l volume-tile.apk && sha256sum volume-tile.apk && echo BUILD_OK
