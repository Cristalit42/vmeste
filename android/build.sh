#!/usr/bin/env bash
# Сборка APK без Android Studio и Gradle. Проверено на Ubuntu 24.04:
#   sudo apt install default-jdk-headless aapt apksigner zipalign dalvik-exchange libandroid-23-java
#
# Подпись: по умолчанию создаётся тестовый ключ debug.jks.
# Для своего: KEYSTORE=/путь/key.jks KEYSTORE_PASS=пароль ./build.sh
# Android обновит приложение поверх старого, только если ключ тот же самый.
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
KEYSTORE=${KEYSTORE:-debug.jks}
export KEYSTORE_PASS=${KEYSTORE_PASS:-debugpass}

rm -rf build; mkdir -p build/classes
javac -nowarn -source 8 -target 8 -encoding UTF-8 -bootclasspath "$SDK" -d build/classes src/kg/vmeste/app/*.java
dalvik-exchange --dex --min-sdk-version=26 --output=build/classes.dex build/classes
aapt package -f -0 arsc -M AndroidManifest.xml -S res -I "$SDK" -F build/unaligned.apk
(cd build && aapt add unaligned.apk classes.dex > /dev/null)
zipalign -f 4 build/unaligned.apk build/aligned.apk
[ -f "$KEYSTORE" ] || keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KEYSTORE_PASS" -alias k -keyalg RSA -keysize 2048 -validity 10000 -dname CN=Vmeste
apksigner sign --ks "$KEYSTORE" --ks-pass env:KEYSTORE_PASS --min-sdk-version 26 --out build/Vmeste.apk build/aligned.apk
apksigner verify --min-sdk-version 26 build/Vmeste.apk
echo "Готово: android/build/Vmeste.apk"
