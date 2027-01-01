# halogen: Peonist 가 배포하는 컨테이너 이미지를 그대로 쓴다. AMD Strix Halo(gfx1151) 전용.
image=ghcr.io/peonist-ai/halogen-flash-server
runtime() { if have podman; then echo podman; elif have docker && docker info >/dev/null 2>&1; then echo docker; fi; }
case "$1" in
probe)
	[ "$(uname -m)" = x86_64 ] || no "x86_64 전용입니다"
	gfx | grep -qx 110501 || no "AMD Strix Halo(Ryzen AI Max, gfx1151) 전용입니다"
	kfd_ok
	r=$(runtime)
	[ -n "$r" ] || no "podman 이나 docker 가 필요합니다" "sudo apt install podman"
	out supported 1
	out variant "$r"
	out recommended "$r"
	;;
install) # 버전 종류
	img="$image:$2"
	mkdir -p "$DIR/versions/$2"
	# 원래 있던 이미지는 다른 프로그램의 것이므로 엔진을 지울 때 남긴다
	if "$3" image inspect "$img" >/dev/null 2>&1; then
		say "이미 있는 이미지를 씁니다"
		[ -e "$DIR/versions/$2/image" ] || : >"$DIR/versions/$2/shared"
	else
		say "이미지를 받습니다: $img"
		"$3" pull "$img" >&2
	fi
	printf '%s\n' "$img" >"$DIR/versions/$2/image"
	say "실행을 확인합니다"
	"$3" run --rm --entrypoint /bin/sh "$img" -c 'test -x /opt/halogen/bin/halogen' || die "이미지를 실행할 수 없습니다"
	for d in "$DIR"/versions/*; do
		[ "$d" = "$DIR/versions/$2" ] || [ -e "$d/shared" ] || [ ! -e "$d/image" ] || "$3" rmi "$(cat "$d/image")" >&2 || :
	done
	activate "$2"
	;;
remove)
	r=$(runtime)
	for d in "$DIR"/versions/*; do
		[ -e "$d/image" ] && [ ! -e "$d/shared" ] && [ -n "$r" ] && { "$r" rmi "$(cat "$d/image")" >&2 || :; }
	done
	rm -rf "$DIR"
	;;
reap) # 이름: 멈춘 엔진이 남긴 컨테이너 정리
	r=$(runtime)
	[ -z "$r" ] || "$r" rm -f -t 10 "$2" >/dev/null 2>&1 || :
	;;
esac
