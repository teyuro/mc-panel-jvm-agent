#!/bin/sh
# 面板的 JVM agent（W095）的編譯：generic 的 Dockerfile 在編譯階段執行，本機測試也用同一支。
# 用法：build.sh <這個資料夾> <輸出資料夾>；產出 <輸出資料夾>/jvm-agent.jar。
# --release 8：1.2.5～1.16 的伺服器用 Java 8 跑。--date 固定 jar 裡的時間，同樣的原始碼編出同樣的 jar。
set -eu
SRC="$1"
OUT="$2"
rm -rf "$OUT/classes"
mkdir -p "$OUT/classes"
# shellcheck disable=SC2046  # 原始碼的路徑不含空白
javac --release 8 -Xlint:-options -encoding UTF-8 -d "$OUT/classes" $(find "$SRC/src" -name '*.java' | sort)
jar --create --file "$OUT/jvm-agent.jar" --manifest "$SRC/MANIFEST.MF" --date=2026-01-01T00:00:00Z -C "$OUT/classes" .
