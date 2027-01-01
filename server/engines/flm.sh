# FastFlowLM: AMD XDNA2 NPU 전용. 공식 릴리스의 이식형 묶음을 쓴다. 내려받기와 해시 확인은 데몬이 한다.
case "$1" in
probe)
	[ "$(uname -m)" = x86_64 ] || no "x86_64 전용입니다"
	npu=
	for d in /sys/class/accel/accel*/device; do
		[ "$(cat "$d/vendor" 2>/dev/null)" = 0x1022 ] && npu=$(cat "$d/device")
	done
	[ -n "$npu" ] || no "AMD NPU(Ryzen AI)가 없거나 드라이버(amdxdna)가 꺼져 있습니다"
	[ "$npu" = 0x17f0 ] || no "XDNA2 NPU(Ryzen AI 300 이후)가 필요합니다"
	ok=
	for a in /dev/accel/accel*; do [ -r "$a" ] && [ -w "$a" ] && ok=1; done
	[ -n "$ok" ] || no "NPU 를 쓸 권한이 없습니다" "sudo usermod -aG render $(id -un)"
	l=$(ulimit -Hl)
	[ "$l" = unlimited ] || no "NPU 가 쓸 메모리를 고정할 권한이 없습니다 (memlock $l KiB)" \
		"echo '$(id -un) - memlock unlimited' | sudo tee /etc/security/limits.d/90-tether-npu.conf 후 서버 재부팅"
	out supported 1
	gfx | grep -qx 110501 && out warning "이 기종(Strix Halo)은 GPU 와 NPU 를 동시에 쓰면 컴퓨터가 멈출 수 있습니다. Tether 는 둘을 함께 켜지 않지만, 다른 프로그램의 GPU 사용은 막지 못합니다"
	out variant npu
	out recommended npu
	;;
install) # 버전 종류 압축파일
	t="$DIR/versions/.new"
	rm -rf "$t"
	mkdir -p "$t"
	say "압축을 풉니다"
	tar -xzf "$4" -C "$t" --no-same-owner
	# 묶음 안에 폴더가 하나 더 있을 수 있다
	if [ ! -e "$t/flm" ]; then
		for d in "$t"/*/; do [ -e "$d/flm" ] && mv "$d" "$DIR/versions/.in" && rm -rf "$t" && mv "$DIR/versions/.in" "$t" && break; done
	fi
	[ -x "$t/flm" ] && [ -e "$t/model_list.json" ] || die "받은 파일에 flm 이 없습니다"
	say "실행을 확인합니다"
	FLM_DISABLE_UPDATE_CHECK=1 "$t/flm" version >&2 || die "flm 을 실행할 수 없습니다"
	rm -rf "$DIR/versions/$2"
	mv "$t" "$DIR/versions/$2"
	activate "$2"
	;;
remove) rm -rf "$DIR" ;;
esac
