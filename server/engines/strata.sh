# Strata: 공식 설치 스크립트로 전용 폴더에 설치한다. 릴리스 서명과 해시는 그 스크립트가 확인한다.
# 모델 종류마다 다른 실행 파일은 모델을 받을 때 Strata 가 components 에 받는다.
case "$1" in
probe)
	[ "$(uname -m)" = x86_64 ] || no "x86_64 전용입니다"
	getconf GNU_LIBC_VERSION >/dev/null 2>&1 || no "glibc 를 쓰는 리눅스가 필요합니다"
	kind=
	# 드라이버 575 이상, RTX 20(연산 등급 7.5) 이상
	n=$(nvidia-smi --query-gpu=driver_version,compute_cap --format=csv,noheader 2>/dev/null) || n=
	if [ -n "$n" ]; then
		if printf '%s\n' "$n" | awk -F '[., ]+' '$1 >= 575 && ($(NF-1) * 100 + $NF) >= 705 { ok = 1 } END { exit !ok }'; then
			kind=cuda
		else
			old="NVIDIA RTX 20 이상과 드라이버 575 이상이 필요합니다"
		fi
	fi
	if [ -z "$kind" ] && gfx | grep -qE '^(10030[0-2]|11000[0-3]|11050[0-2]|12000[01])$'; then
		kfd_ok
		kind=rocm
	fi
	[ -n "$kind" ] || no "${old:-NVIDIA RTX 20 이상이나 AMD RX 6000 이상(RDNA 2~4) GPU 가 필요합니다}"
	have curl || have wget || need "curl 이 필요합니다"
	ready
	out supported 1
	out variant "$kind"
	out recommended "$kind"
	;;
install) # 버전 종류 공식스크립트
	t="$DIR/versions/$2"
	if [ ! -e "$t/ok" ]; then
		rm -rf "$t"
		mkdir -p "$t"
		export STRATA_DATA_DIR="$t/data" STRATA_BIN_DIR="$t/bin" XDG_DATA_HOME="$DIR/home" XDG_STATE_HOME="$DIR/home" XDG_CONFIG_HOME="$DIR/home" XDG_CACHE_HOME="$DIR/home" \
			STRATA_HOME="$DIR/home" STRATA_COMPONENTS_DIR="$DIR/components" STRATA_FEED="https://github.com/Niko1221/Strata/releases/download/$2"
		sh "$4" >&2 || die "Strata 를 설치하지 못했습니다"
		# 지금 쓸 수 있는 모델을 한 줄에 하나씩 JSON 으로 적는다
		cat >"$t/list.py" <<'PY'
import dataclasses, json, sys
sys.path.insert(0, sys.argv[1])
from strata_cli.launch.catalog import Catalog
c = Catalog()
keys = ("family", "family_title", "model", "id", "download_gb", "fit_gb", "verdict", "mem_verdict", "recommended")
for r in c.rows():
    if r.offered and not r.experimental and not r.custom:
        d = dataclasses.asdict(r)
        print(json.dumps({**{k: d[k] for k in keys}, "context": max(c.contexts_for(r.family, r.model))}))
PY
		cat >"$t/list" <<'SH'
#!/bin/sh
t=$(dirname "$0")/data/terminal/current
exec "$t/python/bin/python3" -I "$(dirname "$0")/list.py" "$t"
SH
		# 모델폴더 계열 모델 컨텍스트 슬롯 포트: 지금 남은 메모리에 맞춰 설정을 다시 만들고 실행한다
		cat >"$t/run" <<'SH'
#!/bin/sh
set -eu
t=$(dirname "$0")
s="$t/bin/strata"
"$s" install --family "$2" --model "$3" --context "$4" --parallel "$5" --port "$6" --vision no --yes --no-start --output jsonl \
	--data-dir "$1/setup" --models-dir "$1/files" </dev/null >"$1/plan.jsonl"
c=$("$t/data/terminal/current/python/bin/python3" -I -c 'import json, os, sys
l = [json.loads(x).get("run_config") for x in open(sys.argv[1], encoding="utf-8")]
sys.stdout.buffer.write(os.fsencode([x for x in l if x][-1]))' "$1/plan.jsonl")
[ -f "$c" ] || { echo "실행 설정을 만들지 못했습니다" >&2; exit 1; }
exec "$s" serve --profile "$c" --host 127.0.0.1 --port "$6" --offline
SH
		chmod 700 "$t/list" "$t/run"
		say "실행을 확인합니다"
		"$t/list" >"$t/models.jsonl" && grep -q '"family"' "$t/models.jsonl" || die "이 버전의 Strata 는 아직 지원하지 않습니다"
		: >"$t/ok"
	fi
	activate "$2"
	;;
remove) rm -rf "$DIR" ;;
esac
