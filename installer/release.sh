#!/bin/sh
# 릴리스 산출물을 만든다: dist/v<버전>/{manifest.json, manifest.json.sig, tether-<target>}
# 사용: installer/release.sh [버전]
#   TETHER_SIGNING_KEY  Ed25519 개인키(PEM). 기본 ~/.config/tether-dev/dev-signing.pem
#   TETHER_SIGNING_PUB  위 키의 공개키. 지정하면 결과를 이 키로 확인한다. 정식 배포는 installer/release-signing.pub
#   TETHER_DIST         출력 폴더. 기본 installer/dist
#   TETHER_TARGETS      기본 "x86_64-unknown-linux-musl aarch64-unknown-linux-musl"
set -eu
here=$(cd "$(dirname "$0")" && pwd)
server=$here/../server
version=${1:-$(sed -n 's/^version = "\(.*\)"/\1/p' "$server/Cargo.toml" | head -n 1)}
key=${TETHER_SIGNING_KEY:-$HOME/.config/tether-dev/dev-signing.pem}
dist=${TETHER_DIST:-$here/dist}
targets=${TETHER_TARGETS:-x86_64-unknown-linux-musl aarch64-unknown-linux-musl}
cache=${TETHER_DEV_CACHE:-$HOME/.cache/tether-dev/server}
[ -r "$key" ] || { echo "서명 키가 없습니다: $key" >&2; exit 1; }

out=$dist/v$version
rm -rf "$out.tmp"
mkdir -p "$out.tmp"
trap 'rm -rf "$out.tmp"' EXIT
arts=
for t in $targets; do
    TETHER_VERSION=$version "$server/dev/cargo.sh" zigbuild --release --locked --target "$t" >&2
    cp "$cache/target/$t/release/tether" "$out.tmp/tether-$t"
    chmod 755 "$out.tmp/tether-$t"
    h=$(sha256sum <"$out.tmp/tether-$t" | cut -d' ' -f1)
    n=$(wc -c <"$out.tmp/tether-$t")
    arts="$arts${arts:+,}{\"target\":\"$t\",\"file\":\"tether-$t\",\"sha256\":\"$h\",\"size\":$n}"
done
printf '{"schema":1,"version":"%s","protocol":1,"artifacts":[%s]}\n' "$version" "$arts" >"$out.tmp/manifest.json"
openssl pkeyutl -sign -rawin -inkey "$key" -in "$out.tmp/manifest.json" | base64 | tr -d '\n' >"$out.tmp/manifest.json.sig"
# 배포할 공개키로 바로 확인한다
if [ -n "${TETHER_SIGNING_PUB:-}" ]; then
    "$here/verify.sh" "$out.tmp" "$TETHER_SIGNING_PUB"
elif [ -z "${TETHER_SIGNING_KEY:-}" ]; then
    "$here/verify.sh" "$out.tmp"
fi
rm -rf "$out"
mv "$out.tmp" "$out"
trap - EXIT
echo "$out"
