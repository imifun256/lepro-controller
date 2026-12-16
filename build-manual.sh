#!/bin/bash
# Manual APK build (kotlinc + aapt2 + d8 + apksigner).
# Used because this VM's egress proxy breaks Java HTTPS tunneling, so
# Gradle cannot download AGP/dependencies here. The Gradle project files
# are kept for building in a normal environment (./gradlew assembleRelease).
set -euo pipefail
cd "$(dirname "$0")"
TC="$HOME/workspace/android-toolchain"
export JAVA_HOME="$TC/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$TC/sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
PAHO="$TC/deps/paho.jar"
STDLIB="$TC/kotlinc/lib/kotlin-stdlib.jar"
OUT=build/manual
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/res"

echo "== aapt2 compile/link =="
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
sed 's|<manifest |<manifest package="dev.imifun.leprocontroller" |' \
  app/src/main/AndroidManifest.xml > "$OUT/AndroidManifest.xml"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" \
  --manifest "$OUT/AndroidManifest.xml" \
  -A app/src/main/assets \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 14 --version-name 2.3 \
  "$OUT/res.zip"

echo "== kotlinc =="
JAVA_OPTS="-Xmx768m" "$TC/kotlinc/bin/kotlinc" \
  -classpath "$ANDROID_JAR:$PAHO" \
  -jvm-target 17 \
  -d "$OUT/classes" \
  app/src/main/java/dev/imifun/leprocontroller/*.kt

echo "== d8 =="
"$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" \
  --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') "$PAHO" "$STDLIB"

echo "== package =="
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex)
# d8 only dexes .class files; jar resources (Paho ResourceBundle
# .properties, META-INF/services, kotlin_module, ...) must be merged
# into the APK manually or Paho dies with MissingResourceException
# (logcat bundle) at MQTT setup. Exclude jar signature/manifest files.
mkdir -p "$OUT/jarres"
for jar in "$PAHO" "$STDLIB"; do
  (cd "$OUT/jarres" && unzip -qo "$jar" \
    -x '*.class' 'META-INF/MANIFEST.MF' 'META-INF/*.SF' 'META-INF/*.RSA' \
       'META-INF/*.DSA' 'META-INF/maven/*' '*.html')
done
(cd "$OUT/jarres" && zip -qr ../unsigned.apk .)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "== sign =="
# shellcheck disable=SC1091
source <(sed 's/^/export /' keystore/keystore.properties)
"$BT/apksigner" sign --ks keystore/release.jks \
  --ks-pass "pass:$storePassword" --key-pass "pass:$keyPassword" \
  --ks-key-alias "$keyAlias" \
  --out "$OUT/lepro-controller.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/lepro-controller.apk"
"$BT/aapt2" dump badging "$OUT/lepro-controller.apk" | head -5
ls -l "$OUT/lepro-controller.apk"
