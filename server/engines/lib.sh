# 엔진 관리 스크립트의 공통 부분. 데몬이 각 스크립트 앞에 붙여 /bin/sh 로 실행한다.
# 표준 출력은 데몬이 읽는 key=value, 표준 오류는 사용자에게 보이는 기록이다.
# DIR: 이 엔진만 쓰는 폴더 (~/.local/share/tether/engines/<엔진>)
set -eu
export LC_ALL=C
: "${DIR:?}"
say() { printf '%s\n' "$*" >&2; }
out() { printf '%s=%s\n' "$1" "$2"; }
die() { say "$*"; exit 1; }
have() { command -v "$1" >/dev/null 2>&1; }
no() { out supported 0; out reason "$1"; exit 0; }
# 서버 관리자가 미리 해 두어야 하는 것. 모아 두었다가 ready 에서 한꺼번에 알린다.
# 방법은 저장소 README 의 "서버 사전 준비" 에 있다. Tether 는 관리자 권한을 쓰지 않는다.
why=
need() { why="$why${why:+, }$1"; }
prepare() { out prepare 1; }
ready() {
	[ -n "$why" ] || return 0
	prepare
	no "$why"
}
rw_any() { for f in "$@"; do [ -r "$f" ] && [ -w "$f" ] && return 0; done; return 1; }
# AMD GPU 의 gfx 번호 목록 (예: 110501)
gfx() { cat /sys/class/kfd/kfd/topology/nodes/*/properties 2>/dev/null | awk '$1 == "gfx_target_version" && $2 > 0 { print $2 }'; }
kfd_ok() {
	[ -c /dev/kfd ] || no "AMD GPU 드라이버(/dev/kfd)가 없습니다"
	rw_any /dev/kfd && rw_any /dev/dri/renderD* || need "GPU 를 쓸 권한이 없습니다"
}
# 다 만들어진 버전 폴더로 한 번에 바꾸고 이전 버전을 지운다
activate() {
	ln -sfn "versions/$1" "$DIR/current.new"
	mv -Tf "$DIR/current.new" "$DIR/current"
	for d in "$DIR"/versions/*; do
		[ "${d##*/}" = "$1" ] || rm -rf "$d"
	done
}
