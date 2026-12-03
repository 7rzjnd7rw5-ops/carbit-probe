#!/bin/bash
# Carbit 探测器 构建脚本（无 Gradle，直接用 build-tools 手工打包）
# 依赖: JDK (javac) + build-tools(aapt2/d8/zipalign/apksigner) + android.jar
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
JDK="${JDK_HOME:?请先 export JDK_HOME（JDK 根目录）}"
export PATH="$JDK/bin:$PATH"
BT="${BUILD_TOOLS:?请先 export BUILD_TOOLS（build-tools 目录）}"
ANDROID_JAR="${ANDROID_JAR:?请先 export ANDROID_JAR（android.jar）}"
ZXING_JAR="${ZXING_JAR:?请先 export ZXING_JAR（zxing.jar）}"
OUT="$ROOT/build"

rm -rf "$OUT"
mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "== 1/6 资源编译 =="
"$BT/aapt2" compile --dir "$ROOT/res" -o "$OUT/res/resources.zip"

echo "== 2/6 资源链接 =="
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --auto-add-overlay \
  "$OUT/res/resources.zip"

# 渠道注入：CHANNEL=beta（默认，测试版）/prod（正式版）。
# 同包名同签名，仅热更新清单与下载目录按渠道分开；值写进 BuildChannel.java 后编译。
CHANNEL="${CHANNEL:-beta}"
case "$CHANNEL" in
  beta|prod) ;;
  *) echo "CHANNEL 只能是 beta 或 prod，当前: $CHANNEL"; exit 1 ;;
esac
sed -i '' -E 's/(public static final String CHANNEL = ")[^"]*(";)/\1'"$CHANNEL"'\2/' \
  "$ROOT/src/io/carbit/probe/BuildChannel.java"
echo "== 渠道：$CHANNEL =="

echo "== 3/6 javac =="
find "$ROOT/src" -name '*.java' > "$OUT/sources.txt"
"$JDK/bin/javac" -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$ANDROID_JAR" -classpath "$ZXING_JAR" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "== 4/6 dex =="
java -cp "${R8_JAR:-/tmp/cpbuild/r8.jar}" com.android.tools.r8.D8 --min-api 26 --lib "$ANDROID_JAR" --release \
  --output "$OUT/dex" $(find "$OUT/classes" -name '*.class') "$ZXING_JAR"

echo "== 5/6 合入 dex =="
cd "$OUT" && cp base.apk unsigned.apk
zip -q -j unsigned.apk dex/classes.dex

echo "== 6/6 对齐 + 签名 =="
"$BT/zipalign" -f -p 4 unsigned.apk aligned.apk
# 用自己的 keystore 签名：导出 KS / KS_PASS / KS_ALIAS 后再跑本脚本
KS="${KS:-$ROOT/keystore.jks}"
case "$KS" in /*) ;; *) KS="$ROOT/$KS" ;; esac   # 相对路径一律按工程根解析（这时的 cwd 是 $OUT）
KS_PASS="${KS_PASS:?请设置 KS_PASS（keystore 密码）}"
KS_ALIAS="${KS_ALIAS:-carbit}"
if [ ! -f "$KS" ]; then
  echo "找不到 keystore：$KS 。先 keytool -genkeypair 生成一个（release 签名要用自己的，"
  echo "并把它对应的 SHA1 填到高德/第三方后台，否则校验不过）"
  exit 1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --ks-key-alias "$KS_ALIAS" --out "$ROOT/CarbitProbe.apk" aligned.apk

# 8.159：出包后把签名证书指纹打出来，只做区分、不做拦截。
# 背景：8.154~8.156 那三版是拿工作区里另一把 keystore-test.jks 签的（证书 1A:59…），
# 8.150 及以前、8.157 之后是 keystore.jks（证书 E2:3D…）。包名 8.155 起统一成
# io.carbit.launcher，同一包名换钥匙就装不上（签名不一致），所以必须一眼看出是哪种。
CERT=$("$JDK_HOME/bin/keytool" -printcert -jarfile "$ROOT/CarbitProbe.apk" 2>/dev/null \
        | awk '/SHA256:/{print $2; exit}')
case "$CERT" in
  E2:3D:C4:3B:C8:6F:5E:E6:FD:DA:33:7A:30:0B:89:70:14:01:99:33:E4:75:98:B2:F1:87:D8:10:44:7E:AC:AA)
    echo "签名证书：$CERT  ← 正式钥匙（keystore.jks）" ;;
  *)
    echo "签名证书：$CERT  ← ⚠ 不是正式钥匙（正式是 E2:3D:C4:3B:…），"
    echo "  这是测试签名（如 keystore-test.jks）。同包名换钥匙装不上去，"
    echo "  真要装到已有正式版的手机上，得先卸载原包。" ;;
esac

echo
echo "OK -> $ROOT/CarbitProbe.apk"
ls -lh "$ROOT/CarbitProbe.apk"
