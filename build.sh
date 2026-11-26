#!/data/data/com.termux/files/usr/bin/bash
# build.sh — 在 Termux 内构建 Termux Player APK
# 工具: aapt2 + javac(openjdk) + d8 + apksigner, 签名用 termux 公开 testkey
set -e
cd "$(dirname "$0")"
ROOT="$PWD"
OUT="$ROOT/out"
SDK="$ROOT/sdk/android.jar"
KS="$ROOT/testkey_untrusted.jks"

[ -f "$SDK" ] || { echo "缺 $SDK"; exit 1; }
[ -f "$KS" ] || { echo "缺 $KS"; exit 1; }
unzip -l "$SDK" | grep -q resources.arsc || { echo "android.jar 缺 resources.arsc"; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen"

echo "[1/5] aapt2 compile + link"
aapt2 compile --dir res -o "$OUT/res.zip"
aapt2 link -o "$OUT/app.unsigned.apk" \
    -I "$SDK" \
    --manifest app/AndroidManifest.xml \
    --java "$OUT/gen" \
    --auto-add-overlay \
    --min-sdk-version 26 --target-sdk-version 28 \
    "$OUT/res.zip"

echo "[2/5] javac"
find app/src "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 8 -target 8 -nowarn -encoding UTF-8 \
    -bootclasspath "$SDK" \
    -d "$OUT/classes" \
    @"$OUT/sources.txt" 2> "$OUT/javac.log" \
    || { cat "$OUT/javac.log"; exit 1; }

echo "[3/5] d8 dex"
(
  cd "$OUT/classes"
  d8 --release --lib "$SDK" --min-api 26 --output "$OUT" \
     $(find . -name '*.class' | sed 's|^\./||')
) > "$OUT/d8.log" 2>&1 || { cat "$OUT/d8.log"; exit 1; }
[ -f "$OUT/classes.dex" ] || { cat "$OUT/d8.log"; echo "d8 未产出 classes.dex"; exit 1; }

echo "[4/5] 打包"
cd "$OUT"
cp app.unsigned.apk app.apk
zip -q app.apk classes.dex

echo "[5/5] apksigner 签名 (termux 公开 testkey)"
apksigner sign \
    --ks "$KS" \
    --ks-pass pass:xrj45yWGLbsO7W0v \
    --ks-key-alias alias \
    --key-pass pass:xrj45yWGLbsO7W0v \
    --out "$ROOT/player-signed.apk" \
    "$OUT/app.apk"
apksigner verify --print-certs "$ROOT/player-signed.apk" | head -2
echo
echo "DONE: $ROOT/player-signed.apk ($(stat -c%s "$ROOT/player-signed.apk") bytes)"
