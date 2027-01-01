# stable-diffusion.cpp: 이미지와 영상 생성. 공식 릴리스의 실행 파일을 쓴다. 내려받기와 해시 확인은 데몬이 한다.
ldhas() { { ldconfig -p 2>/dev/null || /sbin/ldconfig -p 2>/dev/null; } | grep -q "$1"; }
unz() {
	if have unzip; then
		unzip -q -o "$1" -d "$2" >&2
	elif have python3; then
		python3 -I -m zipfile -e "$1" "$2" >&2
	else
		return 1
	fi
}
case "$1" in
probe)
	[ "$(uname -m)" = x86_64 ] || no "x86_64 전용입니다"
	g=$(getconf GNU_LIBC_VERSION 2>/dev/null | awk '{ split($2, a, "."); print a[1] * 100 + a[2] }')
	[ "${g:-0}" -ge 239 ] || no "glibc 2.39 이상이 필요합니다 (Ubuntu 24.04 이후)"
	have unzip || have python3 || pkg "unzip 이 필요합니다" unzip
	ready
	out supported 1
	best=cpu
	if ldhas libvulkan.so.1 && rw_any /dev/dri/renderD*; then
		out variant vulkan
		best=vulkan
	elif ls /dev/dri/renderD* >/dev/null 2>&1; then
		rw_any /dev/dri/renderD* || fix gpu
		if ! ldhas libvulkan.so.1; then
			out hint "GPU 를 쓰려면: sudo apt install libvulkan1 mesa-vulkan-drivers"
			if have apt-get; then fix pkg:libvulkan1; fix pkg:mesa-vulkan-drivers; fi
		else
			out hint "GPU 를 쓰려면: sudo usermod -aG render,video $(id -un)"
		fi
	fi
	if have nvidia-smi && nvidia-smi >/dev/null 2>&1; then
		out variant cuda12
		best=cuda12
	fi
	out variant cpu
	out recommended "$best"
	;;
install) # 버전 종류 압축파일
	v="$2-$3"
	t="$DIR/versions/.new"
	rm -rf "$t"
	mkdir -p "$t"
	say "압축을 풉니다"
	unz "$4" "$t" || die "압축을 풀지 못했습니다"
	[ -f "$t/sd-cli" ] || die "받은 파일에 sd-cli 가 없습니다"
	chmod +x "$t/sd-cli"
	say "실행을 확인합니다"
	LD_LIBRARY_PATH="$t" "$t/sd-cli" --list-devices >&2 || die "sd-cli 를 실행할 수 없습니다"
	rm -rf "$DIR/versions/$v"
	mv "$t" "$DIR/versions/$v"
	activate "$v"
	;;
remove) rm -rf "$DIR" ;;
esac
