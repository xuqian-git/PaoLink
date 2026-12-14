#!/usr/bin/env bash
# 从 MiAuto 发布包取出 ICCOA SDK（classes3.dex），把手机上显示的车机名改成 PaoLink，放到 app/libs/icar-sdk.dex。
# SDK 闭源、不进 git；产物同时留一份在 .private/。用法：tools/build-sdk.sh [MiAuto-x.y.z.apk]
# 不带参数时用 MiAuto 0.1.1 的公开发布包，本地没有就自动下载并核对 SHA-256。
# 需要：apktool、perl、unzip、curl、shasum。
set -euo pipefail
cd "$(dirname "$0")/.."
MIAUTO_VERSION=0.1.1
MIAUTO_SHA256=3a348c59cffe3d97f1f7f2d51483d97c4981d83b391a15696c454c6febbc1b45
APK="${1:-.private/download/MiAuto-$MIAUTO_VERSION.apk}"
NAME="${PAOLINK_CAR_NAME:-PaoLink}"
if [ ! -f "$APK" ]; then
  [ $# -eq 0 ] || { echo "找不到 $APK" >&2; exit 1; }
  mkdir -p "$(dirname "$APK")"
  curl -fsSL --retry 3 -o "$APK.part" \
    "https://github.com/PiggyBackBayonet/MiAuto/releases/download/v$MIAUTO_VERSION/MiAuto-$MIAUTO_VERSION.apk"
  echo "$MIAUTO_SHA256  $APK.part" | shasum -a 256 -c - >/dev/null
  mv "$APK.part" "$APK"
fi
mkdir -p .private app/libs
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

apktool d -r -f -o "$WORK/dec" "$APK" >/dev/null
# apktool 在 Windows 上可能输出 CRLF，后续按行正则统一允许两种换行。
find "$WORK/dec" -name '*.smali' -type f -exec perl -pi -e 's/\r$//' {} +
DEVICE="$(find "$WORK/dec" -path '*/com/share/connect/Device.smali' -print -quit)"
SDK_DIR="$(basename "$(dirname "$(dirname "$(dirname "$(dirname "$DEVICE")")")")")"
# getPName()/getShortName() 无条件返回常量，SDK 里没有别的入口能改显示名。
grep -q 'const-string v0, "MiAutoCar"' "$DEVICE"
NAME="$NAME" perl -pi -e 's/const-string v0, "MiAutoCar"/const-string v0, "$ENV{NAME}"/' "$DEVICE"
# 建 P2P 组前 SDK 会先关车机热点，普通应用关不掉就整次连接失败；车机热点常开，跳过这一步，热点和 P2P 并存。
P2P="$(find "$WORK/dec" -path '*/com/share/connect/wifip2p/WifiP2pService.smali' -print -quit)"
perl -0pi -e 's/(\.method private needWaitCloseTethering\(\)Z\r?\n    \.locals \d+\r?\n)(?:    \.line [^\n]*\r?\n|\s)+/$1    const\/4 v0, 0x0\n\n    return v0\n/ or die "needWaitCloseTethering body not found\n"' "$P2P"
# 车机麦克风交给 PaoLink 自己录（com.paopao.paolink.audio.CarMic）：零跑等车「通话」音源录出来全是 0，
# 它单声道 16k 的参数查询还卡死过车机音频服务。SDK 不再查参数、不建录音器（两步直接算成功），
# 录音线程一开头就交给 CarMic。
REC="$(find "$WORK/dec" -path '*/com/ucar/vehiclesdk/recorder/CarAudioRecorder.smali' -print -quit)"
perl -0pi -e 's/(\.method public run\(\)V\n    \.locals \d+\n)/$1\n    invoke-static {p0}, Lcom\/paopao\/paolink\/audio\/CarMic;->capture(Ljava\/lang\/Object;)Z\n\n    move-result v0\n\n    if-eqz v0, :paolink_sdk_capture\n\n    return-void\n\n    :paolink_sdk_capture\n/ or die "CarAudioRecorder.run not found\n"' "$REC"
perl -0pi -e 's/(\.method private initBuffer\(\)Z\n    \.locals \d+\n)/$1\n    const\/4 v0, 0x1\n\n    return v0\n/ or die "initBuffer not found\n"' "$REC"
perl -0pi -e 's/(\.method private initRecorder\(\)Z\n    \.locals \d+\n)/$1\n    const\/4 v0, 0x1\n\n    return v0\n/ or die "initRecorder not found\n"' "$REC"
# 通话声音写喇叭时顺手记成回声参考（com.paopao.paolink.audio.CallPlayback）。
PLAY="$(find "$WORK/dec" -path '*/com/ucar/vehiclesdk/player/AudioPlayerV2$PlayThread.smali' -print -quit)"
perl -pi -e '$n += s/invoke-virtual \{(v\d+, v\d+, v\d+, v\d+, v\d+)\}, Landroid\/media\/AudioTrack;->write\(\[BIII\)I/invoke-static {$1}, Lcom\/paopao\/paolink\/audio\/CallPlayback;->write(Landroid\/media\/AudioTrack;[BIII)I/; END { die "AudioTrack.write sites: $n\n" unless $n == 2 }' "$PLAY"
# 电话流必须进入通话模式：SDK 默认不设置系统 MODE_IN_COMMUNICATION，也不打开扬声器。
AUDIO_MGR="$(find "$WORK/dec" -path '*/com/ucar/vehiclesdk/player/AudioPlayerMgr.smali' -print -quit)"
[ -n "$AUDIO_MGR" ] || { echo "AudioPlayerMgr.smali not found" >&2; exit 1; }
OLD='    const/4 v0, 0x0

    iput-boolean v0, p0, Lcom/ucar/vehiclesdk/player/AudioPlayerMgr;->mEnabledSetCallMode:Z'
NEW='    const/4 v0, 0x1

    iput-boolean v0, p0, Lcom/ucar/vehiclesdk/player/AudioPlayerMgr;->mEnabledSetCallMode:Z'
export OLD NEW
perl -0pi -e 's/\Q$ENV{OLD}\E/$ENV{NEW}/ or die "AudioPlayerMgr call-mode flag not found\n"' "$AUDIO_MGR"
grep -q 'const/4 v0, 0x1

    iput-boolean v0, p0, Lcom/ucar/vehiclesdk/player/AudioPlayerMgr;->mEnabledSetCallMode:Z' "$AUDIO_MGR"
# 手机每次蓝牙连上车机都记一下（com.paopao.paolink.core.BleProbe）：OPPO 会先连上来读车机信息再去手机上弹窗，
# 这时自动换配对码会让手机手里的信息过期，所以刚有手机连过就先别换。
GATT="$(find "$WORK/dec" -path '*/com/share/connect/ble/BluetoothLeService$GattServerCallback.smali' -print -quit)"
perl -0pi -e 's/(\.method public onConnectionStateChange\(Landroid\/bluetooth\/BluetoothDevice;II\)V\n    \.locals \d+\n(?:    \.param [^\n]*\n)*)/$1\n    invoke-static {p3}, Lcom\/paopao\/paolink\/core\/BleProbe;->onGattState(I)V\n/ or die "GattServerCallback.onConnectionStateChange not found\n"' "$GATT"
apktool b -o "$WORK/rebuilt.apk" "$WORK/dec" >/dev/null
DEX="classes${SDK_DIR#smali_classes}.dex"
unzip -q -o "$WORK/rebuilt.apk" "$DEX" -d "$WORK/out"
cp "$WORK/out/$DEX" .private/icar-sdk.dex
cp "$WORK/out/$DEX" app/libs/icar-sdk.dex
echo "SDK -> app/libs/icar-sdk.dex ($(wc -c < app/libs/icar-sdk.dex) B, 车机名 $NAME)"
