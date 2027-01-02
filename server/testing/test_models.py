#!/usr/bin/env python3
"""엔진 설치와 모델 검색·내려받기 시험. 가짜 Hugging Face 와 llama.cpp 릴리스를 띄우고 제품 그대로의 데몬을 격리된 홈에서 돌린다.
사용: test_models.py 실행파일"""
import hashlib, http.server, io, json, os, shutil, socket, sqlite3, struct, subprocess, sys, tarfile, tempfile, threading, time, unittest
from pathlib import Path
from urllib.parse import parse_qs, urlparse

BIN = str(Path(sys.argv.pop(1)).resolve())
REPO, SHA = "acme/Tiny-GGUF", "a" * 40


def gguf(pad):
    s = lambda t: struct.pack("<Q", len(t)) + t.encode()
    kv = [("general.architecture", 8, s("llama")), *((f"llama.{k}", 4, struct.pack("<I", v)) for k, v in
          [("block_count", 4), ("embedding_length", 64), ("attention.head_count", 8), ("context_length", 16384)])]
    return b"GGUF" + struct.pack("<IQQ", 3, 0, len(kv)) + b"".join(s(k) + struct.pack("<I", t) + v for k, t, v in kv) + os.urandom(pad)


# 진짜 llama-server 대신 뜨는 것. 인자를 기록하고 정해진 답을 흘려보낸다
ENGINE = r'''#!/usr/bin/env python3
import http.server, json, sys
if "--version" in sys.argv: print("version: VER"); sys.exit()
port = int(sys.argv[sys.argv.index("--port") + 1])
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def out(self, b, t="application/json"):
        self.send_response(200); self.send_header("content-type", t); self.send_header("content-length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self): self.out(b"{}")
    def do_POST(self):
        r = json.loads(self.rfile.read(int(self.headers["content-length"])))
        say = "VER " + r["model"] + " " + json.dumps(r.get("chat_template_kwargs"))
        ev = [{"choices": [{"index": 0, "delta": {"content": say}}]}, {"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]}, {"choices": [], "usage": {"prompt_tokens": 1, "completion_tokens": 1}}]
        self.out(b"".join(b"data: " + json.dumps(e).encode() + b"\n\n" for e in ev) + b"data: [DONE]\n\n", "text/event-stream")
http.server.ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
'''


def archive(tag):
    b = io.BytesIO()
    with tarfile.open(fileobj=b, mode="w:gz") as t:
        i = tarfile.TarInfo(f"llama-{tag}/llama-server")
        d = ENGINE.replace("VER", tag).encode()
        i.size, i.mode = len(d), 0o755
        t.addfile(i, io.BytesIO(d))
    return b.getvalue()


class Web(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    log, cut, slow, tag, bad_hash, files = [], {}, 0, "b1", False, {}

    def log_message(self, *a):
        pass

    def out(self, b, code=200, **h):
        self.send_response(code)
        for k, v in h.items():
            self.send_header(k, v)
        self.send_header("content-length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        W, u = Web, urlparse(self.path)
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        rng = self.headers.get("range")
        W.log.append((u.path, q, rng, self.headers.get("authorization")))
        base = f"http://127.0.0.1:{self.server.server_port}"
        if u.path == "/llama/releases/latest/download/nightly-tag.txt":
            return self.out(W.tag.encode())
        if u.path.startswith("/llama/releases/tags/"):
            t = u.path.rsplit("/", 1)[1]
            n = f"llama-{t}-bin-ubuntu-{'arm64' if os.uname().machine == 'aarch64' else 'x64'}.tar.gz"
            b = W.files.setdefault("/dl/" + n, archive(t))
            return self.out(json.dumps({"assets": [{"name": n, "size": len(b), "digest": "sha256:" + hashlib.sha256(b).hexdigest(), "browser_download_url": base + "/dl/" + n}]}).encode())
        if u.path == "/strata/releases/latest":
            return self.out(b'{"tag_name": "v9.9.9"}')
        if u.path == "/strata/releases/tags/v9.9.9":
            b = (Path(__file__).parent / "fake_strata.sh").read_text().replace("#ENGINE", ENGINE.split("\n", 3)[3].replace("VER", "strata")).encode()
            W.files["/dl/install.sh"] = b
            return self.out(json.dumps({"assets": [{"name": "install.sh", "size": len(b), "digest": "sha256:" + hashlib.sha256(b).hexdigest(), "browser_download_url": base + "/dl/install.sh"}]}).encode())
        if u.path == "/api/models":
            m = {"id": REPO, "downloads": 5, "likes": 1, "pipeline_tag": "text-generation", "gated": False, "gguf": {"architecture": "llama", "chat_template": "{{tools}} enable_thinking"}}
            return self.out(json.dumps([m, {**m, "id": "acme/Embed", "pipeline_tag": "feature-extraction"}]).encode(), link=f'<{base}/api/models?cursor=zz%3D>; rel="next"')
        if u.path == "/ms/openapi/v1/models":
            ms = {"id": "acme/Only-MS-GGUF", "downloads": 3, "likes": 0, "params": 1000, "tags": ["library:gguf"], "tasks": ["text-generation"]}
            return self.out(json.dumps({"success": True, "data": {"models": [ms], "total_count": 1}}).encode())
        if u.path == "/ms/api/v1/models/acme/Only-MS-GGUF/repo/files":
            fs = [{"Path": n, "Size": len(b), "Sha256": hashlib.sha256(b).hexdigest(), "Type": "blob"} for n, b in MODEL.items()]
            return self.out(json.dumps({"Code": 200, "Data": {"Files": fs}}).encode())
        if u.path == "/api/models/" + REPO:
            sib = [{"rfilename": n, "size": len(b), "lfs": {"sha256": "0" * 64 if W.bad_hash else hashlib.sha256(b).hexdigest()}} for n, b in MODEL.items()]
            return self.out(json.dumps({"sha": SHA, "gated": False, "cardData": {"license": "mit"}, "siblings": sib, "gguf": {"chat_template": "{{tools}} enable_thinking", "context_length": 16384}}).encode())
        pre = f"/{REPO}/resolve/{SHA}/"
        if u.path.startswith("/ms/models/acme/Only-MS-GGUF/resolve/master/"):
            pre = "/ms/models/acme/Only-MS-GGUF/resolve/master/"
        b = MODEL.get(u.path[len(pre):]) if u.path.startswith(pre) else W.files.get(u.path)
        if b is None:
            return self.out(b"no", 404)
        at = int(rng.split("=")[1].rstrip("-")) if rng else 0
        self.send_response(206 if rng else 200)
        if rng:
            self.send_header("content-range", f"bytes {at}-{len(b) - 1}/{len(b)}")
        self.send_header("content-length", str(len(b) - at))
        self.end_headers()
        end = W.cut.pop(u.path.rsplit("/", 1)[1], None) or len(b)
        try:
            for i in range(at, end, 65536):
                self.wfile.write(b[i:min(i + 65536, end)])
                self.wfile.flush()
                time.sleep(W.slow)
        except OSError:
            pass
        if end != len(b):
            self.close_connection = True
            self.connection.shutdown(2)


MODEL = {"Tiny-Q4_K_M.gguf": gguf(3_000_000), "Tiny-Q8_0-00001-of-00002.gguf": gguf(10_000), "Tiny-Q8_0-00002-of-00002.gguf": os.urandom(9000), "mmproj-F16.gguf": b"x", "README.md": b"x"}


class T(unittest.TestCase):
    def setUp(self):
        Web.log, Web.cut, Web.slow, Web.tag, Web.bad_hash, Web.files = [], {}, 0, "b1", False, {}
        self.web = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Web)
        threading.Thread(target=self.web.serve_forever, daemon=True).start()
        b = f"http://127.0.0.1:{self.web.server_port}"
        self.home = Path(tempfile.mkdtemp(prefix="tm-", dir=os.environ.get("TMPDIR")))
        (self.home / "proj").mkdir()
        self.env = {"PATH": os.environ["PATH"], "HOME": str(self.home), "TETHER_HOME": str(self.home / "t 공백"), "TETHER_HF_URL": b, "TETHER_MS_URL": b + "/ms", "TETHER_SHARED_BLOBS": str(self.home / "shared"), "TETHER_LLAMA_URL": b + "/llama", "TETHER_LLAMA_API": b + "/llama"}

    def tearDown(self):
        self.stop()
        self.web.shutdown()
        self.web.server_close()
        shutil.rmtree(self.home, ignore_errors=True)

    def cli(self, *a):
        return subprocess.run([BIN, "cli", *a, "--json"], capture_output=True, env=self.env, text=True, timeout=60)

    def stop(self):
        subprocess.run([BIN, "cli", "--no-start", "shutdown", "--force"], capture_output=True, env=self.env)
        time.sleep(0.5)

    def rpc(self, m, ok=True, **p):
        r = self.cli("rpc", m, json.dumps(p))
        if not ok:
            self.assertNotEqual(r.returncode, 0, r.stdout)
            return r.stdout + r.stderr
        self.assertEqual(r.returncode, 0, f"{m}: {r.stdout}{r.stderr}")
        return json.loads(r.stdout)

    def job(self, jid, *states, t=40):
        end = time.time() + t
        while time.time() < end:
            j = next((j for j in self.rpc("job.list")["items"] if j["id"] == jid), None)
            if j is None or j["state"] in states:
                return j
            time.sleep(0.1)
        self.fail(f"작업이 {states} 가 되지 않음: {j}")

    def engine(self, id="llama_cpp"):
        return next(e for e in self.rpc("engine.list")["items"] if e["id"] == id)

    def get(self, variant="Tiny-Q4_K_M"):
        return self.rpc("model.install", engine="llama_cpp", id=REPO, variant=variant)["job"]["id"]

    def chat(self, thread, cat, effort):
        n = f"c{time.time()}"
        self.rpc("turn.start", thread_id=thread, client_id=n, text="안녕", profile_id=cat, thinking=effort)
        for _ in range(200):
            t = self.rpc("thread.list", limit=5)["items"][0]
            if t["state"] == "idle" or t["state"] == "failed":
                break
            time.sleep(0.1)
        db = sqlite3.connect(self.home / "t 공백/state/tether.db")
        return [r[0] for r in db.execute("select data from events where type in ('message.completed','turn.completed') order by seq desc limit 2")]

    def test_all(self):
        # 처음에는 아무 모델도 없고 시험용 어댑터도 보이지 않는다
        self.assertEqual([a["id"] for a in self.rpc("adapter.list")["adapters"]], ["llama_cpp", "halogen", "snowllm", "strata", "flm", "sdcpp"])
        d = self.rpc("config.get")["document"]
        self.assertEqual((d["models"], d["profiles"], d["default_profile_id"]), ([], [], None))
        e = self.engine()
        self.assertTrue(e["supported"] and "cpu" in e["variants"] and e["installed"] is None and e["latest"] == "b1", e)
        # 검색
        r = self.rpc("model.search", engine="llama_cpp", query="tiny")
        self.assertEqual([(m["id"], m["tools"]) for m in r["items"]][0], (REPO, True))
        self.assertEqual(json.loads(r["next_cursor"]), {"h": "zz=", "m": None})
        self.assertEqual([x[1]["search"] for x in Web.log[-2:]], ["tiny"] * 2)
        v = self.rpc("model.files", engine="llama_cpp", id=REPO)
        self.assertEqual({x["id"]: x["fit"] for x in v["variants"]}, {"Tiny-Q4_K_M": "ok", "Tiny-Q8_0": "ok"}, v)
        self.assertEqual([x["id"] for x in v["variants"] if x["recommended"]], ["Tiny-Q4_K_M"])
        for bad in ("../x", "a/b?c=1", "x"):
            self.rpc("model.install", ok=False, engine="llama_cpp", id=bad, variant="x")
        # GPU 를 못 쓰는 가짜 엔진이므로 cpu 로 고정해 먼저 설치하고, 모델은 끊겨도 이어받는다
        self.assertEqual(self.job(self.rpc("engine.install", id="llama_cpp", variant="cpu")["job"]["id"], "done", "failed")["state"], "done")
        Web.cut["Tiny-Q4_K_M.gguf"] = 1_000_000
        j = self.job(self.get(), "done", "failed")
        self.assertEqual(j["state"], "done", j)
        got = [x[2] for x in Web.log if x[0].endswith("Q4_K_M.gguf")]
        self.assertEqual(got[0], None)
        self.assertRegex(got[1], r"^bytes=\d+-$")
        c = self.rpc("config.get")["document"]
        self.assertEqual(c["default_profile_id"], c["profiles"][0]["id"])
        md, pf = c["models"][0], c["profiles"][0]
        self.assertEqual((pf["settings"]["context_per_slot"], Path(md["settings"]["model_path"]).read_bytes()), (16384, MODEL["Tiny-Q4_K_M.gguf"]))
        self.assertEqual((pf["thinking"], md["vision"], Path(md["settings"]["mmproj"]).name), (["off", "on"], True, "mmproj-F16.gguf"))
        chk = self.rpc("config.validate", document=c)
        self.assertEqual((chk["ok"], chk["issues"]), (True, []))
        m = self.rpc("model.list")["items"]
        self.assertEqual([(x["ready"], x["profiles"]) for x in m], [(True, [pf["id"]])])
        # 받은 모델과 대화. 엔진은 자동으로 뜬다
        cat, key = m[0]["profiles"][0], m[0]["key"]
        pr = self.rpc("project.create", name="p", path=str(self.home / "proj"))
        t = self.rpc("thread.create", project_id=pr["id"], title=None)["id"]
        out = self.chat(t, cat, "off")
        self.assertIn(f"b1 {key}", out[1])
        self.assertIn("false", out[1])
        # 업데이트하면 돌던 엔진을 멈추고 새 버전으로 바꾼다
        self.stop()
        Web.tag = "b2"
        self.assertEqual(self.job(self.rpc("engine.install", id="llama_cpp")["job"]["id"], "done", "failed")["state"], "done")
        self.assertEqual(self.engine()["installed"], {"version": "b2", "variant": "cpu"})
        self.assertIn(f"b2 {key}", self.chat(t, cat, "on")[1])
        self.assertEqual(len(list((self.home / "t 공백/share/engines/llama_cpp/versions").iterdir())), 1)
        # 조각난 모델, 같은 것을 다시 받아도 하나만 남는다
        for _ in range(2):
            self.assertEqual(self.job(self.get("Tiny-Q8_0"), "done", "failed")["state"], "done")
        self.assertEqual(len(self.rpc("config.get")["document"]["profiles"]), 2)
        # 쓰는 모델이 있으면 엔진을 지울 수 없다
        self.assertIn("conflict", self.rpc("engine.remove", ok=False, id="llama_cpp"))
        for x in self.rpc("model.list")["items"]:
            self.rpc("model.remove", key=x["key"])
        d = self.rpc("config.get")["document"]
        self.assertEqual((d["models"], d["profiles"], d["default_profile_id"]), ([], [], None))
        self.assertEqual(list((self.home / "t 공백/share/models").iterdir()), [])
        self.assertIn("삭제", self.rpc("turn.start", ok=False, thread_id=t, client_id="z", text="x", profile_id=cat, thinking="on"))
        self.rpc("engine.remove", id="llama_cpp")
        self.assertIsNone(self.engine()["installed"])

    def test_strata(self):
        # 가짜 GPU 와 가짜 배포판으로 설치, 목록, 내려받기, 실행 설정을 확인한다
        b = self.home / "fake"
        b.mkdir()
        (b / "nvidia-smi").write_text('#!/bin/sh\ncase "$*" in *compute_cap*) echo "$FAKE_GPU" ;; *--query-gpu=*) echo "Fake, 8192, 0, 0" ;; esac\n')
        (b / "nvidia-smi").chmod(0o755)
        self.env.update(PATH=f"{b}:{self.env['PATH']}", FAKE_GPU="470.10, 7.5", TETHER_STRATA_API=f"http://127.0.0.1:{self.web.server_port}/strata")
        if not Path("/dev/kfd").exists():
            self.assertIn("드라이버 575", self.engine("strata")["reason"])
            self.stop()
        self.env["FAKE_GPU"] = "620.70.06, 7.5"
        e = self.engine("strata")
        self.assertEqual((e["supported"], e["variants"], e["latest"]), (True, ["cuda"], "v9.9.9"), e)
        j = self.job(self.rpc("engine.install", id="strata")["job"]["id"], "done", "failed")
        self.assertEqual(j["state"], "done", j)
        r = self.rpc("model.search", engine="strata", query="tiny")
        self.assertEqual([(m["id"], m["name"]) for m in r["items"]], [("tiny", "Tiny Family")])
        v = self.rpc("model.files", engine="strata", id="tiny")
        self.assertEqual([(x["id"], x["fit"], x["recommended"]) for x in v["variants"]], [("S", "ok", True), ("M", "slow", False)], v)
        j = self.job(self.rpc("model.install", engine="strata", id="tiny", variant="S")["job"]["id"], "done", "failed")
        self.assertEqual((j["state"], j["done"]), ("done", j["total"]), j)
        d = self.rpc("config.get")["document"]
        pf, md = d["profiles"][0], d["models"][0]
        self.assertEqual((md["id"], pf["settings"]["context_per_slot"], pf["thinking"]), ("tiny-s", 32768, ["off", "low", "medium", "high"]))
        pr = self.rpc("project.create", name="p", path=str(self.home / "proj"))
        t = self.rpc("thread.create", project_id=pr["id"], title=None)["id"]
        self.assertIn("strata tiny-s", self.chat(t, pf["id"], "off")[1])
        a = json.loads((Path(md["settings"]["model_dir"]) / "setup/args.json").read_text())
        self.assertEqual([a[a.index(k) + 1] for k in ("--family", "--model", "--context", "--parallel")], ["tiny", "S", "32768", "1"])
        self.rpc("model.remove", key="tiny-s")
        self.rpc("engine.remove", id="strata")
        self.assertFalse((self.home / "t 공백/share/engines/strata").exists())

    def test_other_source_reuses_the_same_files(self):
        self.job(self.rpc("engine.install", id="llama_cpp", variant="cpu")["job"]["id"], "done")
        r = self.rpc("model.search", engine="llama_cpp", query="")
        self.assertEqual({(x["source"], x["id"]) for x in r["items"]}, {("huggingface", REPO), ("modelscope", "acme/Only-MS-GGUF")}, r)
        self.assertEqual(self.job(self.get(), "done", "failed")["state"], "done")
        n = len(Web.log)
        get = lambda **k: self.job(self.rpc("model.install", engine="llama_cpp", id="acme/Only-MS-GGUF", source="modelscope", **k)["job"]["id"], "done", "failed")
        v = self.rpc("model.files", engine="llama_cpp", id="acme/Only-MS-GGUF", source="modelscope")
        self.assertIn("Tiny-Q4_K_M", [x["id"] for x in v["variants"]])
        j = get(variant="Tiny-Q4_K_M")
        self.assertEqual(j["state"], "done", j)
        # 내용이 같은 파일은 다시 받지 않고 디스크도 더 쓰지 않는다
        self.assertEqual([x[0] for x in Web.log[n:] if "/resolve/" in x[0]], [])
        ms = self.rpc("model.list")["items"]
        f = [next((self.home / "t 공백/share/models" / m["key"]).glob("Tiny-Q4*")) for m in ms]
        self.assertEqual((len(ms), f[0].stat().st_ino), (2, f[1].stat().st_ino))
        # 하나를 지워도 다른 하나는 남고, 모두 지우면 디스크에서도 사라진다
        self.rpc("model.remove", key=ms[0]["key"])
        self.assertEqual(f[1].read_bytes(), MODEL["Tiny-Q4_K_M.gguf"])
        self.rpc("model.remove", key=ms[1]["key"])
        self.assertEqual(list((self.home / "t 공백/share/blobs").iterdir()), [])
        # 이 컴퓨터의 다른 프로그램이 받아 둔 것도 쓴다
        b = MODEL["Tiny-Q4_K_M.gguf"]
        d = self.home / ".cache/huggingface/hub/models--acme--Tiny/blobs"
        d.mkdir(parents=True)
        (d / hashlib.sha256(b).hexdigest()).write_bytes(b)
        n = len(Web.log)
        self.assertEqual(get(variant="Tiny-Q4_K_M")["state"], "done")
        self.assertEqual([x[0] for x in Web.log[n:] if "Q4_K_M" in x[0]], [])
        self.assertIn("invalid_params", self.rpc("model.install", ok=False, engine="halogen", id="a/b", source="modelscope", variant="x"))

    def test_cancel_restart_and_failures(self):
        self.job(self.rpc("engine.install", id="llama_cpp", variant="cpu")["job"]["id"], "done")
        Web.slow = 0.15
        a, b = self.get(), self.get("Tiny-Q8_0")
        self.assertEqual(self.get(), a, "같은 작업이 두 번 들어감")
        self.assertIn("busy", self.rpc("engine.remove", ok=False, id="llama_cpp"))
        while self.job(a, "running")["done"] < 300_000:
            time.sleep(0.1)
        self.rpc("job.cancel", id=b)
        self.assertEqual(self.job(b, "cancelled")["state"], "cancelled")
        # 데몬이 갑자기 죽어도 다음 데몬이 이어받는다
        pid = int((self.home / "t 공백/state/daemon.lock").read_text().split()[0])
        os.kill(pid, 9)
        while (st := Path(f"/proc/{pid}/stat")).exists() and st.read_text().rsplit(")", 1)[1].split()[0] != "Z":
            time.sleep(0.02)
        # 프로세스가 죽은 뒤에도 소켓이 잠깐 열려 있을 수 있다
        while True:
            with socket.socket(socket.AF_UNIX) as s:
                try:
                    s.connect(str(self.home / "t 공백/state/daemon.sock"))
                except ConnectionRefusedError:
                    break
            time.sleep(0.02)
        Web.slow = 0
        n = len(Web.log)
        self.assertEqual(self.job(a, "done", "failed")["state"], "done")
        self.assertTrue(any(x[2] for x in Web.log[n:] if x[0].endswith("Q4_K_M.gguf")), "처음부터 다시 받음")
        # 취소하면 받던 것을 지울 수 있고, 다시 시도하면 끝까지 받는다
        Web.slow = 0.15
        MODEL["Tiny-Q8_0-00001-of-00002.gguf"] = gguf(2_000_000)
        self.rpc("job.retry", id=b)
        self.job(b, "running")
        time.sleep(0.5)
        self.rpc("job.cancel", id=b)
        self.assertEqual(self.job(b, "cancelled")["state"], "cancelled")
        self.assertEqual([x["ready"] for x in self.rpc("model.list")["items"]], [True, False])
        Web.slow, Web.bad_hash = 0, True
        self.rpc("job.retry", id=b)
        j = self.job(b, "failed", "done")
        self.assertEqual(j["state"], "failed")
        self.assertIn("해시", j["error"])
        self.rpc("job.cancel", id=b)
        self.assertIsNone(next((x for x in self.rpc("job.list")["items"] if x["id"] == b), None))
        self.rpc("model.remove", key=next(x["key"] for x in self.rpc("model.list")["items"] if not x["ready"]))
        self.assertEqual(len(self.rpc("model.list")["items"]), 1)

    def test_old_gateway_and_mock_are_removed(self):
        self.rpc("config.get")
        self.rpc("secret.set", name="gw-luna", value="secret-value")
        self.rpc("secret.set", name="hf_token", value="hf_secret")
        self.stop()
        eff = [{"id": "low", "label": "l", "context_limit": 32768, "max_output_tokens": 4096, "compact_at": 20000, "params": {}}]
        old = {"schema": 1, "default_catalog_id": "g", "backends": [
            {"id": "mock", "name": "가짜", "adapter": "mock", "settings": {}},
            {"id": "gw", "name": "게이트웨이", "adapter": "openai", "settings": {"base_url": "http://127.0.0.1:1/v1", "auth_secret": "gw-luna"}}],
            "catalog": [{"id": i, "name": i, "backend_id": b, "model": "x", "default_effort": "low", "efforts": eff} for i, b in (("m", "mock"), ("g", "gw"))]}
        db = sqlite3.connect(self.home / "t 공백/state/tether.db")
        cols = [r[1] for r in db.execute("pragma table_info(config)")] or [r[1] for r in db.execute("pragma table_info(config_revisions)")]
        name = "config" if db.execute("select 1 from sqlite_master where name='config'").fetchone() else "config_revisions"
        doc = next(c for c in cols if c in ("document", "doc"))
        db.execute(f"update {name} set {doc}=?", (json.dumps(old),))
        db.commit()
        db.close()
        g = self.rpc("config.get")
        self.assertEqual((g["document"]["models"], g["document"]["profiles"], g["document"]["default_profile_id"]), ([], [], None))
        self.assertEqual(self.rpc("secret.list")["names"], ["hf_token"])
        self.assertIn("validation_failed", self.rpc("config.rollback", ok=False, revision=g["revision"], base_revision=g["revision"]))
        self.rpc("model.search", engine="llama_cpp", query="")
        self.assertEqual({x[0]: x[3] for x in Web.log[-2:]}, {"/api/models": "Bearer hf_secret", "/ms/openapi/v1/models": None})


if __name__ == "__main__":
    unittest.main(verbosity=2)
