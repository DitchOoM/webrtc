#!/usr/bin/env bash
# Whether a session over the mobile network goes on when Wi-Fi comes up, on a device that has both: phone-two-networks.sh <serial> [address of this
# computer as the device sees it]. An emulator has a mobile network and a Wi-Fi, and sees its computer at 10.0.2.2. It switches the device's Wi-Fi
# and mobile data off and on, and leaves both on. A phone needs a SIM with data, and an address of this computer that both its networks reach.
set -euo pipefail
cd "$(dirname "$0")/.."
serial=${1:?the serial of a device}
host=${2:-10.0.2.2}
at=${2:-127.0.0.1}
port=${WEBRTC_PHONE_PORT:-47811}
adb="${ANDROID_HOME:?}/platform-tools/adb -s $serial"
gradle="./gradlew --no-scan --no-watch-fs --max-workers=2"

$gradle :webrtc:assembleAndroidDeviceTest :webrtc-ice:assembleAndroidDeviceTest :webrtc:compileTestKotlinJvm
WEBRTC_PHONE_AT=$at WEBRTC_PHONE_SEEN_AS=$host WEBRTC_PHONE_PORT=$port WEBRTC_PHONE_SECONDS=240 $gradle :webrtc:jvmTest --rerun --tests '*PeerForAPhone*' -i >"${TMPDIR:-/tmp}/phone-peer.log" 2>&1 &
peer=$!
for _ in $(seq 120); do nc -z localhost "$port" && break; sleep 1; done

run() { # <module> <class>
    local apk="$1/build/outputs/apk/androidTest/$1-androidTest.apk" app
    app=$("$(ls -d "$ANDROID_HOME"/build-tools/*/ | tail -1)aapt2" dump packagename "$apk")
    $adb install -r -t "$apk" >/dev/null
    $adb shell am instrument -w -e class "$2" -e peer "$host:$port" "$app/androidx.test.runner.AndroidJUnitRunner"
    $adb uninstall "$app" >/dev/null
}
$adb logcat -c
run webrtc-ice com.ditchoom.webrtc.ice.NetworksOfAPhoneTest || true
run webrtc com.ditchoom.webrtc.MobilePathOnAPhoneTest || true
$adb logcat -d -s two-networks
wait "$peer"
