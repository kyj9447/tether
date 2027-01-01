# llama.cpp: 공식 릴리스의 실행 파일을 쓴다. 내려받기와 해시 확인은 데몬이 한다.
ldhas() { { ldconfig -p 2>/dev/null || /sbin/ldconfig -p 2>/dev/null; } | grep -q "$1"; }
case "$1" in
probe)
	case "$(uname -m)" in x86_64 | aarch64) ;; *) no "지원하지 않는 CPU 입니다: $(uname -m)" ;; esac
	getconf GNU_LIBC_VERSION >/dev/null 2>&1 || no "glibc 를 쓰는 리눅스가 필요합니다"
	ldhas libgomp.so.1 || pkg "libgomp 가 필요합니다" libgomp1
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
	if have nvidia-smi; then
		c=$(nvidia-smi 2>/dev/null | sed -n 's/.*CUDA Version: *\([0-9]*\)\.\([0-9]*\).*/\1 \2/p' | head -n 1)
		if [ -n "$c" ]; then
			set -- ${c}
			n=$(($1 * 100 + $2))
			if [ "$n" -ge 1305 ]; then
				out variant cuda-13.5
				best=cuda-13.5
			elif [ "$n" -ge 1208 ] && [ "$(uname -m)" = x86_64 ]; then
				out variant cuda-12.8
				best=cuda-12.8
			fi
		fi
	fi
	out variant cpu
	out recommended "$best"
	;;
install) # 버전 종류 압축파일...
	v="$2-$3"
	t="$DIR/versions/.new"
	rm -rf "$t"
	mkdir -p "$t"
	shift 3
	for f in "$@"; do
		say "압축을 풉니다"
		tar -xzf "$f" -C "$t" --no-same-owner --strip-components=1
	done
	[ -x "$t/llama-server" ] || die "받은 파일에 llama-server 가 없습니다"
	say "실행을 확인합니다"
	"$t/llama-server" --version >&2 || die "llama-server 를 실행할 수 없습니다"
	case "$v" in
	*-cpu) ;;
	*) "$t/llama-server" --list-devices 2>&1 | tee /dev/stderr | grep -qE '^ +[A-Za-z]+[0-9]+:' || die "이 엔진이 쓸 수 있는 GPU 를 찾지 못했습니다" ;;
	esac
	rm -rf "$DIR/versions/$v"
	mv "$t" "$DIR/versions/$v"
	activate "$v"
	;;
remove) rm -rf "$DIR" ;;
esac
