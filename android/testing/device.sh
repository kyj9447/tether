#!/bin/sh
# 연결된 휴대폰에서 계측 시험을 돌린다. adb reverse 로 127.0.0.1 컨테이너에만 접속한다.
# 사용: device.sh SERIAL   (먼저 ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest)
set -eu
serial=${1:?기기 일련번호}
here=$(cd "$(dirname "$0")" && pwd)
D="adb -s $serial"
info=$("$here/box.sh" start device | tail -n 1)
get() { printf '%s' "$info" | sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\).*/\1/p"; }
port=$(get port)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"; $D reverse --remove tcp:$port >/dev/null 2>&1 || true; "$here/box.sh" stop device; $D uninstall dev.tether.app.test >/dev/null 2>&1 || true' EXIT
$D reverse "tcp:$port" "tcp:$port" >/dev/null
gen() { n=$1; shift; ssh-keygen -q -C t -f "$tmp/$n" "$@"; }
gen ed25519 -t ed25519 -N ''; gen ecdsa256 -t ecdsa -b 256 -N ''; gen ecdsa521 -t ecdsa -b 521 -N ''; gen rsa -t rsa -b 3072 -N ''
gen ed25519_enc -t ed25519 -N pw; gen ecdsa_enc -t ecdsa -N pw; gen rsa_enc -t rsa -b 2048 -N pw
set -- -e port "$port" -e fingerprint "$(get fingerprint)" -e admin "$(base64 -w0 "$(get key)")"
for f in "$tmp"/*.pub; do n=$(basename "$f" .pub); set -- "$@" -e "$n" "$(base64 -w0 "$tmp/$n")" -e "fp_$n" "$(ssh-keygen -lf "$f" | cut -d' ' -f2)"; done
$D install -r -t "$here/../app/build/outputs/apk/debug/app-debug.apk" >/dev/null
$D install -r -t "$here/../app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" >/dev/null
out=$($D shell am instrument -w "$@" dev.tether.app.test/androidx.test.runner.AndroidJUnitRunner)
printf '%s\n' "$out"
$D logcat -d -s tether-test:I | grep 생성 || true
case $out in *"OK ("*) ;; *) exit 1 ;; esac
