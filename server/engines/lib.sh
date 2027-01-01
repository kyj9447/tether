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
no() { out supported 0; out reason "$1"; [ -z "${2:-}" ] || out hint "$2"; exit 0; }
# 관리자가 한 번 해 주면 풀리는 문제. 모아 두었다가 ready 에서 한꺼번에 알린다.
# fix 는 앱이 아는 작업 이름이다. 실제 명령은 앱에 들어 있고, 여기 적는 명령은 사람이 읽는 안내다.
why= how= fixes=
fix() { out fix "$1"; }
need() { # 이유 안내명령 작업
	why="$why${why:+, }$1"
	how="$how${how:+
}$2"
	fixes="$fixes $3"
}
pkg() { # 이유 패키지
	why="$why${why:+, }$1"
	have apt-get || { how="$how${how:+
}$2 설치"; return 0; }
	how="$how${how:+
}sudo apt install $2"
	fixes="$fixes pkg:$2"
}
ready() {
	[ -n "$why" ] || return 0
	# 손으로 해야 하는 것이 섞여 있어도 나머지는 앱이 해 줄 수 있다
	for f in $fixes; do fix "$f"; done
	out supported 0
	out reason "$why"
	printf '%s\n' "$how" | while IFS= read -r l; do out hint "$l"; done
	exit 0
}
rw_any() { for f in "$@"; do [ -r "$f" ] && [ -w "$f" ] && return 0; done; return 1; }
# AMD GPU 의 gfx 번호 목록 (예: 110501)
gfx() { cat /sys/class/kfd/kfd/topology/nodes/*/properties 2>/dev/null | awk '$1 == "gfx_target_version" && $2 > 0 { print $2 }'; }
kfd_ok() {
	[ -c /dev/kfd ] || no "AMD GPU 드라이버(/dev/kfd)가 없습니다"
	rw_any /dev/kfd && rw_any /dev/dri/renderD* || need "GPU 를 쓸 권한이 없습니다" "sudo usermod -aG render,video $(id -un)" gpu
}
# 다 만들어진 버전 폴더로 한 번에 바꾸고 이전 버전을 지운다
activate() {
	ln -sfn "versions/$1" "$DIR/current.new"
	mv -Tf "$DIR/current.new" "$DIR/current"
	for d in "$DIR"/versions/*; do
		[ "${d##*/}" = "$1" ] || rm -rf "$d"
	done
}
