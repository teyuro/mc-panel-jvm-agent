#!/bin/sh
# 從這個 repo 的原始碼重新編出 jvm-agent.jar，跟正式環境那一份比 SHA-256。
# 需要 JDK 21 以上（javac 的 --release 8、jar 的 --date），哪一家的 JDK 都可以。
set -eu

EXPECTED=24b97a4a68fd3b741866129f6e545090c39b28786cfd299ebde93c29f6ada7f0

cd "$(dirname "$0")"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
mkdir -p "$out/classes"

# shellcheck disable=SC2046  # 原始碼的路徑不含空白
javac --release 8 -Xlint:-options -encoding UTF-8 -d "$out/classes" $(find src -name '*.java' | sort)

# MANIFEST.MF 寫死了 Created-By（正式環境那一份打包時記下的 JDK 版本）：jar 工具只在沒有這一行時才自動補上打包用的 JDK，
# 所以用哪一家、哪一版的 JDK 編都會得到同一個檔案。
jar --create --file "$out/jvm-agent.jar" --manifest MANIFEST.MF --date=2026-01-01T00:00:00Z -C "$out/classes" .

if command -v sha256sum >/dev/null 2>&1; then
    actual="$(sha256sum "$out/jvm-agent.jar" | cut -d' ' -f1)"
else
    actual="$(shasum -a 256 "$out/jvm-agent.jar" | cut -d' ' -f1)"
fi

echo "從原始碼編出來的：$actual"
echo "正式環境那一份：  $EXPECTED"
if [ "$actual" = "$EXPECTED" ]; then
    echo "一致：正式環境的 jar 就是這份原始碼編出來的。"
else
    echo "不一致。" >&2
    exit 1
fi
