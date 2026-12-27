#!/bin/sh
# 컨테이너 안에서 cargo 를 실행한다. 호스트에 Rust 나 C 컴파일러가 필요 없다.
# 사용: dev/cargo.sh test | build --release | zigbuild ...   (RUN=sh 이면 셸 명령)
set -eu
here=$(cd "$(dirname "$0")/.." && pwd)
root=$(cd "$here/.." && pwd)
cache=${TETHER_DEV_CACHE:-$HOME/.cache/tether-dev/server}
image=localhost/tether-test-build
mkdir -p "$cache/cargo" "$cache/target" "$cache/zig" "$cache/tmp"
podman image exists $image || podman build -t $image -f "$here/dev/Containerfile" "$here/dev" >&2
exec podman run --rm --init --name "tether-test-build-$$" \
    -v "$root:/src" -v "$cache:/cache" -w /src/server \
    -e CARGO_HOME=/cache/cargo -e CARGO_TARGET_DIR=/cache/target -e XDG_CACHE_HOME=/cache/zig -e TMPDIR=/cache/tmp \
    ${TETHER_VERSION:+-e TETHER_VERSION} -e HOME=/root -e PATH=/usr/local/cargo/bin:/usr/local/bin:/usr/bin:/bin \
    $image ${RUN:-cargo} "$@"
