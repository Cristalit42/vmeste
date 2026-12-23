#!/usr/bin/env bash
# Симуляция двух телефонов: приглашение, отказ, пауза, перемотка, смена трека, звонок.
# Нужны: JDK, Node.js, пакет libandroid-json-java
set -euo pipefail
cd "$(dirname "$0")"
JSON=${JSON_JAR:-/usr/share/java/com.android.json-android-10.0.0.jar}
[ -d node_modules ] || npm install --silent
rm -rf out; mkdir out
javac -encoding UTF-8 -cp "$JSON" -d out ../src/kg/vmeste/app/{Net,Engine}.java Sim.java
node broker.js & trap "kill $!" EXIT
sleep 1
java -Dstdout.encoding=UTF-8 -cp "out:$JSON" Sim
