#!/bin/bash
# 一条命令发版：构建 → 写清单 → push GitHub → 同步 NAS → 放桌面
# 用法： CHANNEL=beta bash ./publish.sh "本次改动说明"   （CHANNEL=beta 测试版 / prod 正式版）
set -e
cd "$(dirname "$0")"

export JDK_HOME=/tmp/cpbuild/jdk-21.0.13.1+2/Contents/Home
export BUILD_TOOLS=/tmp/bt/android-14
export ANDROID_JAR=/tmp/cpbuild/android.jar
export ZXING_JAR=/tmp/cpbuild/zxing.jar
export R8_JAR=/tmp/cpbuild/r8.jar
export KS_PASS=123456
export KS_ALIAS=carbprobe

# 渠道隔离：beta/prod 各写各的清单与下载目录，互不串推；同包名同签名。
CHANNEL="${CHANNEL:-beta}"
case "$CHANNEL" in
  beta|prod) ;;
  *) echo "CHANNEL 只能是 beta 或 prod，当前: $CHANNEL"; exit 1 ;;
esac
DIR="dist/$CHANNEL"

VC=$(grep -o 'versionCode="[0-9]*"' AndroidManifest.xml | head -1 | tr -dc 0-9)
VN=$(grep -o 'versionName="[^"]*"' AndroidManifest.xml | head -1 | sed 's/.*="//; s/"//')
NOTE="${1:-release $VN}"
echo "== 构建 $VN (vc$VC) 渠道 $CHANNEL =="
bash ./build.sh | tail -3

S=$(shasum -a 256 CarbitProbe.apk | cut -d' ' -f1)
Z=$(stat -f%z CarbitProbe.apk)
mkdir -p "$DIR"
cp CarbitProbe.apk "$DIR/CarbitProbe.apk"
cp CarbitProbe.apk "$DIR/CarbitProbe-oss-$VN.apk"
printf '{"versionCode":%s,"versionName":"%s","size":%s,"sha256":"%s","url":"CarbitProbe.apk"}\n' "$VC" "$VN" "$Z" "$S" > "$DIR/carbit-version.json"

echo "== 脱敏抽查 =="
for k in mycloudnas 192.168.3.60 cgb3d32a5b4064dd17999cbec5 zhoushiba; do
  printf "  %-32s %s\n" "$k" "$(grep -c -a "$k" CarbitProbe.apk)"
done

echo "== push GitHub =="
git add -A
git commit -q -m "$VN $CHANNEL: $NOTE" || true
GIT_SSH_COMMAND="ssh -i ~/.ssh/id_ed25519_github -o StrictHostKeyChecking=no" git add -f "$DIR/CarbitProbe.apk" "$DIR/CarbitProbe-oss-$VN.apk" "$DIR/carbit-version.json"
git commit -q -m "dist $CHANNEL $VN" || true
GIT_SSH_COMMAND="ssh -i ~/.ssh/id_ed25519_github -o StrictHostKeyChecking=no" git push -q origin main

echo "== 同步 NAS（仅留存；App 已不从 NAS 拉更新，更新走 GitHub 渠道目录）=="
scp -o BindAddress=192.168.3.18 -P 8800 -i ~/.ssh/id_ed25519_nas "$DIR/CarbitProbe.apk" zhoushiba@192.168.3.60:/share/homes/zhoushiba/nas-web/site/CarbitProbe.apk
scp -o BindAddress=192.168.3.18 -P 8800 -i ~/.ssh/id_ed25519_nas "$DIR/carbit-version.json" zhoushiba@192.168.3.60:/share/homes/zhoushiba/nas-web/site/carbit-version.json

cp "$DIR/CarbitProbe-oss-$VN.apk" ~/Desktop/
echo ""
echo "发布完成：$VN (vc$VC) 渠道 $CHANNEL  $Z 字节  sha256 $S"
echo "  包     ~/Desktop/CarbitProbe-oss-$VN.apk"
echo "  GitHub https://raw.githubusercontent.com/7rzjnd7rw5-ops/carbit-probe/main/$DIR/carbit-version.json"
echo "  NAS    http://zhoushibadenas.mycloudnas.com:8088/carbit-version.json"
