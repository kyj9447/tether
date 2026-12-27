#!/bin/sh
# 릴리스 폴더의 서명과 해시를 확인한다. 사용: installer/verify.sh DIR [공개키 파일]
set -eu
here=$(cd "$(dirname "$0")" && pwd)
dir=$1
pub=${2:-$here/dev-signing.pub}
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
# 원시 32바이트 공개키 앞에 Ed25519 SubjectPublicKeyInfo 머리말을 붙인다
{ printf '\060\052\060\005\006\003\053\145\160\003\041\000'; base64 -d <"$pub"; } >"$t/pub.der"
base64 -d <"$dir/manifest.json.sig" >"$t/sig"
openssl pkeyutl -verify -pubin -keyform DER -inkey "$t/pub.der" -rawin -in "$dir/manifest.json" -sigfile "$t/sig" >&2
sed 's/},{/}\n{/g' "$dir/manifest.json" | sed -n 's/.*"file":"\([^"]*\)","sha256":"\([^"]*\)".*/\2  \1/p' >"$t/sums"
[ -s "$t/sums" ] || { echo "manifest 에 파일이 없습니다" >&2; exit 1; }
(cd "$dir" && sha256sum -c "$t/sums") >&2
