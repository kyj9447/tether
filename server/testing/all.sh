#!/bin/sh
# 전체 시험: clippy, 단위·통합, 설치 스크립트, 실제 SSH E2E (일반·systemd·linger 없음). 3분쯤 걸린다.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
server=$here/..
cache=${TETHER_DEV_CACHE:-$HOME/.cache/tether-dev/server}
mkdir -p "$cache/tmp"
export TMPDIR="$cache/tmp"
b=tether-x86_64-unknown-linux-musl
"$server/dev/cargo.sh" clippy --all-targets -- -D warnings
"$server/dev/cargo.sh" test --no-fail-fast
old=$("$server/../installer/release.sh")
new=$(TETHER_DIST=$cache/dist TETHER_TARGETS=x86_64-unknown-linux-musl "$server/../installer/release.sh" 99.0.0-test)
# 셸마다 따로 돌려도 서로 영향을 주지 않는다
pids=
for i in 0 1 2 3; do "$here/test_installer.py" "$old/$b" "$new/$b" $i & pids="$pids $!"; done
for p in $pids; do wait "$p"; done
"$here/test_models.py" "$old/$b"
"$here/e2e.py" "$old" "$new"
"$here/e2e.py" "$old" "$new" --systemd
"$here/e2e.py" "$old" "$new" --no-linger
echo "모두 통과"
