# test_models.py 용 가짜 Strata 배포판. 공식 설치 스크립트가 만드는 배치를 흉내 낸다.
set -eu
t=$STRATA_DATA_DIR/terminal/current
mkdir -p "$t/python/bin" "$t/strata_cli/launch" "$STRATA_BIN_DIR"
ln -s "$(command -v python3)" "$t/python/bin/python3"
: >"$t/strata_cli/__init__.py"
: >"$t/strata_cli/launch/__init__.py"
cat >"$t/strata_cli/launch/catalog.py" <<'E'
import dataclasses


@dataclasses.dataclass
class R:
    model: str
    fit_gb: float
    verdict: str
    mem_verdict: str = ""
    recommended: bool = False
    experimental: bool = False
    id: str = "x"
    family: str = "tiny"
    family_title: str = "Tiny Family"
    download_gb: float = 0.001
    offered: bool = True
    custom: bool = False


class Catalog:
    def rows(self):
        return [R("S", 0.01, "fits", recommended=True), R("M", 2.0, "disk", "slower"), R("L", 99999.0, "slower"), R("X", 0.01, "fits", experimental=True)]

    def contexts_for(self, family, model):
        return [8192, 65536]
E
cat >"$STRATA_BIN_DIR/strata" <<'E'
#!/usr/bin/env python3
import http.server, json, os, sys
a = sys.argv[1:]
get = lambda k: a[a.index(k) + 1]
if a[0] == "install":
    for k in ("--data-dir", "--models-dir"):
        os.makedirs(get(k), exist_ok=True)
    open(get("--models-dir") + "/w", "wb").write(b"x" * 9000)
    open(get("--data-dir") + "/args.json", "w").write(json.dumps(a))
    c = get("--data-dir") + "/strata-tiny-s.json"
    open(c, "w").write("{}")
    print(json.dumps({"event": "progress", "label": "w", "done_bytes": 1, "total_bytes": 2}))
    print(json.dumps({"event": "done", "exit_code": 0, "run_config": c}))
    sys.exit()
assert os.path.isfile(get("--profile"))
#ENGINE
E
chmod +x "$STRATA_BIN_DIR/strata"
