#!/bin/bash
# 一条命令发版：构建 → 写清单 → push GitHub → 同步 NAS → 放桌面
# 用法： bash ./publish.sh "本次改动说明"
set -e
cd "$(dirname "$0")"

export JDK_HOME=/tmp/cpbuild/jdk-21.0.13.1+2/Contents/Home
export BUILD_TOOLS=/tmp/bt/android-14
export ANDROID_JAR=/tmp/cpbuild/android.jar
export ZXING_JAR=/tmp/cpbuild/zxing.jar
export R8_JAR=/tmp/cpbuild/r8.jar
export KS_PASS=123456
export KS_ALIAS=carbprobe

VC=$(grep -o 'versionCode="[0-9]*"' AndroidManifest.xml | head -1 | tr -dc 0-9)
VN=$(grep -o 'versionName="[^"]*"' AndroidManifest.xml | head -1 | sed 's/.*="//; s/"//')
NOTE="${1:-release $VN}"
echo "== 构建 $VN (vc$VC) =="
bash ./build.sh | tail -3

S=$(shasum -a 256 CarbitProbe.apk | cut -d' ' -f1)
Z=$(stat -f%z CarbitProbe.apk)
mkdir -p dist
cp CarbitProbe.apk dist/CarbitProbe.apk
cp CarbitProbe.apk "dist/CarbitProbe-oss-$VN.apk"
printf '{"versionCode":%s,"versionName":"%s","size":%s,"sha256":"%s","url":"CarbitProbe.apk"}\n' "$VC" "$VN" "$Z" "$S" > dist/carbit-version.json

echo "== 脱敏抽查 =="
for k in mycloudnas 192.168.3.60 cgb3d32a5b4064dd17999cbec5 zhoushiba; do
  printf "  %-32s %s\n" "$k" "$(grep -c -a "$k" CarbitProbe.apk)"
done

echo "== push GitHub =="
git add -A
git commit -q -m "$VN oss: $NOTE" || true
GIT_SSH_COMMAND="ssh -i ~/.ssh/id_ed25519_github -o StrictHostKeyChecking=no" git add -f dist/CarbitProbe.apk "dist/CarbitProbe-oss-$VN.apk" dist/carbit-version.json
git commit -q -m "dist $VN" || true
GIT_SSH_COMMAND="ssh -i ~/.ssh/id_ed25519_github -o StrictHostKeyChecking=no" git push -q origin main

echo "== 同步 NAS =="
scp -o BindAddress=192.168.3.18 -P 8800 -i ~/.ssh/id_ed25519_nas dist/CarbitProbe.apk zhoushiba@192.168.3.60:/share/homes/zhoushiba/nas-web/site/CarbitProbe.apk
scp -o BindAddress=192.168.3.18 -P 8800 -i ~/.ssh/id_ed25519_nas dist/carbit-version.json zhoushiba@192.168.3.60:/share/homes/zhoushiba/nas-web/site/carbit-version.json

cp "dist/CarbitProbe-oss-$VN.apk" ~/Desktop/
echo ""
echo "发布完成：$VN (vc$VC)  $Z 字节  sha256 $S"
echo "  包     ~/Desktop/CarbitProbe-oss-$VN.apk"
echo "  GitHub https://raw.githubusercontent.com/7rzjnd7rw5-ops/carbit-probe/main/dist/carbit-version.json"
echo "  NAS    http://zhoushibadenas.mycloudnas.com:8088/carbit-version.json"
