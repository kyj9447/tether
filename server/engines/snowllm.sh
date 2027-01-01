# SnowLLM: PyPI 패키지를 전용 가상 환경에 설치한다. AMD Ryzen APU(RDNA 3, 3.5) 전용.
hip="rocm-sdk-core==7.14.0"
index=https://repo.amd.com/rocm/whl-multi-arch/
gfxname() { gfx | awk '/^110003$/ { print "gfx1103" } /^11050[0-3]$/ { print "gfx115" substr($1, 6) }' | head -n 1; }
py() {
	for c in python3.12 python3.13 python3.11 python3.14 python3.10 python3; do
		p=$(command -v "$c") || continue
		"$p" -I -c 'import sys, venv, ensurepip; raise SystemExit(not (3, 10) <= sys.version_info < (3, 15))' 2>/dev/null || continue
		echo "$p"
		return
	done
}
case "$1" in
probe)
	[ "$(uname -m)" = x86_64 ] || no "x86_64 전용입니다"
	gfx | grep -qE '^(110003|11050[0-3])$' || no "AMD Ryzen 내장 GPU(RDNA 3, 3.5)가 필요합니다"
	kfd_ok
	[ -n "$(py)" ] || no "Python 3.10~3.14 와 venv 가 필요합니다" "sudo apt install python3-venv"
	out supported 1
	out variant rocm
	out recommended rocm
	;;
install) # 버전 종류
	t="$DIR/versions/$2"
	if [ ! -e "$t/ok" ]; then
		rm -rf "$t"
		mkdir -p "$DIR/versions"
		"$(py)" -m venv "$t"
		# 수 GB 를 받는다. 중간에 끊기면 그 자리에서 잇고, 다시 시도할 때는 받아 둔 것을 쓴다
		resume=
		pip() {
			"$t/bin/python" -I -m pip install --disable-pip-version-check --no-input --cache-dir "$DIR/cache" --progress-bar off \
				--timeout 60 --retries 10 $resume "$@" >&2 || die "패키지를 받지 못했습니다. 서버의 인터넷 연결을 확인하고 다시 시도하세요"
		}
		pip --upgrade 'pip>=25.1'
		resume="--resume-retries 20"
		say "AMD HIP 실행 환경을 설치합니다"
		pip --index-url "$index" "$hip"
		say "SnowLLM $2 을 설치합니다"
		pip "snowllm==$2"
		# 0.4 까지는 PyTorch 로 돈다. 패키지 의존성에 적혀 있지 않아 공식 설치 스크립트처럼 따로 넣는다
		if ! "$t/bin/python" -I -c 'from importlib.util import find_spec as f; raise SystemExit(f("snowllm.tensor") is None)'; then
			say "이 버전이 쓰는 PyTorch(ROCm)를 설치합니다"
			pip --index-url "$index" "torch[device-$(gfxname)]==2.12.0+rocm7.14.0" "torchvision==0.27.0+rocm7.14.0"
		fi
		say "실행을 확인합니다"
		SNOWLLM_NO_USAGE_STATS=1 "$t/bin/python" -I -c 'import snowllm.serve.api' >&2 || die "SnowLLM 을 실행할 수 없습니다"
		rm -rf "$DIR/cache"
		: >"$t/ok"
	fi
	activate "$2"
	;;
remove) rm -rf "$DIR" ;;
esac
