#!/usr/bin/env python3
"""bootstrap.sh 시험. TETHER_HOME 으로 격리하므로 실제 홈과 systemd 를 건드리지 않는다.
사용: test_installer.py OLD_BINARY NEW_BINARY [셸 번호]   (버전이 다른 두 실제 실행 파일. 번호를 주면 그 셸만 시험한다)"""
import base64, hashlib, http.server, json, os, shutil, signal, socketserver, subprocess, sys, tempfile, threading, time, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = (HERE / "../../installer/bootstrap.sh").resolve()
OLD, NEW = (Path(p).resolve() for p in sys.argv[1:3])
SHELLS = [s for s in (["dash"], ["bash"], ["bash", "--posix"], ["busybox", "sh"]) if shutil.which(s[0])]

def mock(doc):
    """가짜 모델의 설정. 0.1 서버와 지금 서버의 설정 모양이 다르다."""
    return (doc["profiles"] if doc["schema"] == 2 else doc["backends"])[0]["settings"]


def pick(doc):
    return {"profile_id": "mock-chat", "thinking": "low"} if doc["schema"] == 2 else {"catalog_id": "mock-chat", "effort": "low"}



def version(b):
    return json.loads(subprocess.check_output([b, "version", "--json"]))["version"]


class Web(http.server.BaseHTTPRequestHandler):
    """Range 를 지원하고, cut 이 있으면 그 크기에서 한 번 끊는 서버"""
    files, cut, log = {}, {}, []

    def do_GET(self):
        b = self.files.get(self.path)
        if b is None:
            return self.send_error(404)
        r = self.headers.get("Range")
        start = int(r.split("=")[1].split("-")[0]) if r else 0
        self.log.append((self.path, start))
        self.send_response(206 if r else 200)
        if r:
            self.send_header("Content-Range", f"bytes {start}-{len(b) - 1}/{len(b)}")
        self.send_header("Content-Length", str(len(b) - start))
        self.end_headers()
        body = b[start:]
        n = self.cut.pop(self.path, None)
        self.wfile.write(body[:n] if n else body)
        self.close_connection = True

    def log_message(self, *a):
        pass


class T(unittest.TestCase):
    shell = SHELLS[0]

    @classmethod
    def setUpClass(cls):
        socketserver.TCPServer.allow_reuse_address = True
        cls.web = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Web)
        threading.Thread(target=cls.web.serve_forever, daemon=True).start()
        cls.base = f"http://127.0.0.1:{cls.web.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.web.shutdown()
        cls.web.server_close()

    def setUp(self):
        self.home = Path(tempfile.mkdtemp(prefix="ti-", dir=os.environ.get("TMPDIR")))
        self.env = {"PATH": os.environ["PATH"], "HOME": str(self.home), "TETHER_HOME": str(self.home / "t 공백"), "TETHER_TEST_ADAPTERS": "1"}
        self.share = self.home / "t 공백/share"
        Web.files, Web.cut, Web.log = {"/old": OLD.read_bytes(), "/new": NEW.read_bytes()}, {}, []

    def tearDown(self):
        self.cli("shutdown", "--force")
        time.sleep(0.3)
        shutil.rmtree(self.home, ignore_errors=True)

    def sh(self, *args, script=None, env=None):
        p = subprocess.run([*self.shell, "-s", "--", *args], input=script or SCRIPT.read_bytes(), capture_output=True, env={**self.env, **(env or {})}, timeout=120)
        out = [json.loads(l) for l in p.stdout.decode().splitlines()]
        return p.returncode, out, p.stderr.decode()

    def install(self, path, ver=None, sha=None, size=None, src=None, **kw):
        b = Path(path).read_bytes()
        src = src or ("--file", str(path))
        return self.sh("install", "--version", ver or version(path), "--sha256", sha or hashlib.sha256(b).hexdigest(), "--size", str(size or len(b)), *src, **kw)

    def cli(self, *a):
        t = self.share / "current/tether"
        if not t.exists():
            return None
        return subprocess.run([t, "cli", "--no-start", *a, "--json"], capture_output=True, env=self.env, text=True)

    def rpc(self, m, p=None):
        r = self.cli("rpc", m, json.dumps(p or {}))
        self.assertEqual(r.returncode, 0, r.stderr)
        return json.loads(r.stdout)

    def running(self):
        r = self.cli("hello")
        return json.loads(r.stdout)["server_version"] if r and r.returncode == 0 else None

    def good(self, r):
        self.assertTrue(r[1][-1].get("ok"), r)
        self.assertEqual(r[0], 0)
        self.assertEqual([s["name"] for s in r[1] if s.get("state") == "ok"], ["download", "verify", "unpack", "activate", "start", "health"])

    def test_install_idempotent_upgrade(self):
        self.assertIsNone(self.sh("probe")[1][0]["installed_version"])
        self.good(self.install(OLD))
        self.assertEqual(self.running(), version(OLD))
        sid = self.rpc("system.hello")["server_id"]
        up = self.rpc("system.status")["uptime_ms"]
        self.good(self.install(OLD))
        self.assertGreater(self.rpc("system.status")["uptime_ms"], up, "다시 설치하면서 데몬을 재시작함")
        self.assertEqual(self.sh("probe")[1][0]["installed_version"], version(OLD))
        self.good(self.install(NEW))
        self.assertEqual(self.running(), version(NEW))
        self.assertEqual(self.rpc("system.hello")["server_id"], sid, "업그레이드에서 상태가 사라짐")
        self.assertEqual(sorted(p.name for p in (self.share / "versions").iterdir()), sorted([version(OLD), version(NEW)]))
        self.assertFalse((self.share / "install.lock").exists())
        # 데몬이 꺼진 상태에서 다시 실행하면 시작까지 한다
        self.cli("shutdown")
        self.good(self.install(NEW))
        self.assertEqual(self.running(), version(NEW))

    def test_bad_hash_and_size(self):
        self.good(self.install(OLD))
        rc, out, _ = self.install(NEW, sha="0" * 64)
        self.assertEqual((rc, out[-1]["ok"], out[-1]["code"], out[-2]["name"]), (1, False, "hash_mismatch", "verify"))
        rc, out, _ = self.install(NEW, size=5)
        self.assertEqual(out[-1]["code"], "size_mismatch")
        Web.files["/new"] = Web.files["/new"][:-1] + b"X"
        rc, out, _ = self.install(NEW, src=("--url", self.base + "/new"))
        self.assertEqual(out[-1]["code"], "hash_mismatch")
        self.assertEqual(self.running(), version(OLD))
        self.assertFalse((self.share / "versions" / version(NEW)).exists())
        self.assertEqual(list((self.share / "downloads").iterdir()), [], "잘못된 파일이 남으면 다시 받을 수 없다")
        Web.files["/new"] = NEW.read_bytes()
        self.good(self.install(NEW, src=("--url", self.base + "/new")))

    def test_download_resumes(self):
        Web.cut["/new"] = 1_000_000
        self.good(self.install(NEW, src=("--url", self.base + "/new")))
        self.assertEqual([s for p, s in Web.log if p == "/new"][:2], [0, 1_000_000])
        rc, out, _ = self.install(OLD, src=("--url", self.base + "/none"))
        self.assertEqual(out[-1]["code"], "download_failed")

    def fake(self, ver, body="exit 1"):
        f = self.home / "fake"
        f.write_text(f"#!/bin/sh\nif [ \"$1\" = version ]; then echo '{{\"version\":\"{ver}\",\"protocol\":1}}'; exit 0; fi\n{body}\n")
        return f

    def test_failed_health_rolls_back(self):
        # 이전 버전이 없으면 current 를 남기지 않는다
        rc, out, _ = self.install(self.fake("9.9.9"), ver="9.9.9")
        self.assertEqual((out[-1]["code"], out[-1]["rolled_back"]), ("health_failed", False))
        self.assertFalse(os.path.lexists(self.share / "current"))
        self.good(self.install(OLD))
        sid = self.rpc("system.hello")["server_id"]
        rc, out, _ = self.install(self.fake("9.9.9"), ver="9.9.9")
        self.assertEqual((rc, out[-1]["code"], out[-1]["rolled_back"]), (1, "health_failed", True))
        self.assertEqual((self.running(), self.rpc("system.hello")["server_id"]), (version(OLD), sid))
        # 같은 버전 번호의 고장 난 빌드도 원래 파일로 돌아온다
        rc, out, _ = self.install(self.fake(version(OLD)), ver=version(OLD))
        self.assertEqual((out[-1]["code"], out[-1]["rolled_back"]), ("health_failed", True))
        self.assertEqual(self.running(), version(OLD))
        self.assertEqual((self.share / "current/tether").resolve().read_bytes(), OLD.read_bytes())
        # 버전 표기가 다르면 전환 전에 멈춘다
        rc, out, _ = self.install(self.fake("1.0.0"), ver="2.0.0")
        self.assertEqual((out[-1]["code"], self.running()), ("version_mismatch", version(OLD)))

    def test_busy_keeps_running_version(self):
        self.good(self.install(OLD))
        d = self.rpc("config.get")
        mock(d["document"]).update(scenario="long", long_tokens=100000)
        self.rpc("config.apply", {"base_revision": d["revision"], "document": d["document"], "restart": "next_start"})
        p = self.rpc("project.create", {"name": "p", "path": str(self.home / "proj"), "create_dir": True})
        t = self.rpc("thread.create", {"project_id": p["id"], "title": None})
        self.rpc("turn.start", {"thread_id": t["id"], "client_id": "a", "text": "x", **pick(d["document"])})
        rc, out, _ = self.install(NEW)
        self.assertEqual((rc, out[-1]["code"], out[-2]["name"], self.running()), (1, "busy", "activate", version(OLD)))
        self.assertEqual(self.rpc("system.status")["active_turns"], 1)
        self.good(self.install(OLD))  # 같은 버전 확인은 작업을 방해하지 않는다
        self.assertEqual(self.rpc("system.status")["active_turns"], 1)
        self.rpc("turn.interrupt", {"thread_id": t["id"]})
        time.sleep(0.5)
        self.good(self.install(NEW))

    # ------------------------------------------------------------ 스스로 업데이트

    def release(self, path, ver=None):
        """path 를 최신 릴리스로 내놓고, 다음에 설치할 데몬이 그것을 보게 한다."""
        b = Path(path).read_bytes()
        t = f"{os.uname().machine}-unknown-linux-musl"
        m = json.dumps({"schema": 1, "version": ver or version(path), "protocol": 1, "artifacts": [{"target": t, "file": "bin", "sha256": hashlib.sha256(b).hexdigest(), "size": len(b)}]}).encode()
        f = self.home / "m"
        f.write_bytes(m)
        sig = subprocess.check_output(["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", os.path.expanduser("~/.config/tether-dev/dev-signing.pem"), "-in", f])
        Web.files.update({"/r/manifest.json": m, "/r/manifest.json.sig": base64.b64encode(sig), "/r/bin": b})
        self.env.update(TETHER_UPDATE_URL=self.base + "/r", TETHER_UPDATE_PUB=(HERE / "../../installer/dev-signing.pub").read_text(), TETHER_UPDATE_PERIOD_S="1")

    def bridge(self):
        p = subprocess.Popen([self.share / "current/tether", "bridge"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=self.env)
        p.stdin.write(b'{"jsonrpc":"2.0","id":1,"method":"system.hello","params":{"client":"tether-android","client_version":"99.0.0","protocol":1}}\n')
        p.stdin.flush()
        r = json.loads(p.stdout.readline())
        return p, r["result"]["server_version"]

    def until(self, what, f, secs=40):
        end = time.time() + secs
        while not f():
            if time.time() > end:
                self.fail(what)
            time.sleep(0.2)

    def state(self):
        r = self.cli("status")  # 전환하는 동안에는 데몬이 잠깐 없다
        return json.loads(r.stdout)["update"]["state"] if r.returncode == 0 else None

    def test_self_update_waits_for_clients(self):
        self.release(NEW)
        self.good(self.install(OLD))
        p, v = self.bridge()
        self.assertEqual(v, version(OLD))
        self.until("받아 두기", lambda: self.state() == "waiting")
        time.sleep(3)
        self.assertEqual((self.running(), p.poll()), (version(OLD), None))
        p.kill()
        self.until("업데이트", lambda: self.running() == version(NEW))
        # 새 버전이 뜬 뒤에 설치 스크립트가 받은 파일을 지운다
        self.until("받은 파일 정리", lambda: not list((self.share / "incoming").iterdir()))
        p, v = self.bridge()
        p.kill()
        self.assertEqual(v, version(NEW))

    def test_self_update_waits_for_turns_then_survives_reconnects(self):
        self.release(NEW)
        self.good(self.install(OLD))
        d = self.rpc("config.get")
        mock(d["document"]).update(scenario="long", long_tokens=100000)
        self.rpc("config.apply", {"base_revision": d["revision"], "document": d["document"], "restart": "next_start"})
        p = self.rpc("project.create", {"name": "p", "path": str(self.home / "proj"), "create_dir": True})
        t = self.rpc("thread.create", {"project_id": p["id"], "title": None})
        self.rpc("turn.start", {"thread_id": t["id"], "client_id": "a", "text": "x", **pick(d["document"])})
        self.rpc("system.update")
        time.sleep(4)
        s = self.rpc("system.status")
        self.assertEqual((s["active_turns"], s["update"]["state"], self.running()), (1, "waiting", version(OLD)))
        # 앱처럼 끊길 때마다 곧바로 다시 붙어도 이전 버전이 되살아나지 않는다
        seen = [self.bridge()]
        self.rpc("turn.interrupt", {"thread_id": t["id"]})
        end = time.time() + 40
        while seen[-1][1] != version(NEW):
            self.assertLess(time.time(), end)
            seen[-1][0].stdout.read()
            seen.append(self.bridge())
        seen[-1][0].kill()
        self.assertEqual([v for _, v in seen], [version(OLD), version(NEW)])
        self.assertEqual(self.running(), version(NEW))

    def test_self_update_rolls_back_once(self):
        self.good(self.install(OLD))
        self.cli("shutdown")
        self.release(self.fake("100.0.0"), "100.0.0")
        self.good(self.install(OLD))
        log = self.home / "t 공백/state/update.log"
        self.until("되돌리기", lambda: log.exists() and "rolled_back\":true" in log.read_text() and self.running() == version(OLD) and self.state() == "failed", 90)
        n = log.stat().st_mtime
        time.sleep(4)
        self.until("다시 확인한 뒤에도 실패로 남음", lambda: self.state() == "failed", 10)  # 1초마다 잠깐 checking 이 된다
        self.assertEqual((log.stat().st_mtime, self.running()), (n, version(OLD)))

    def test_self_update_rejects_bad_signature_and_old(self):
        self.release(NEW)
        Web.files["/r/manifest.json"] = Web.files["/r/manifest.json"].replace(version(NEW).encode(), b"99.0.1")
        self.good(self.install(OLD))
        self.until("거부", lambda: self.state() == "failed")
        self.assertNotIn("/r/bin", [p for p, _ in Web.log])
        self.release(OLD)
        self.until("최신", lambda: self.state() == "current")
        self.assertEqual(self.running(), version(OLD))

    def test_crashed_install_resumes(self):
        self.good(self.install(OLD))
        # 잠금을 쥔 채 죽은 설치, 미완성 폴더, 전환만 끝난 상태
        lock = self.share / "install.lock"
        lock.mkdir()
        (lock / "owner").write_text(f"{os.getpid()} 12345\n")  # 살아 있는 pid 지만 시작 시각이 다름
        (self.share / "versions" / f".stage-{version(NEW)}").mkdir()
        self.good(self.install(NEW))
        # 살아 있는 소유자의 잠금은 존중한다
        lock.mkdir()
        start = Path(f"/proc/{os.getpid()}/stat").read_text().rsplit(") ", 1)[1].split()[19]
        (lock / "owner").write_text(f"{os.getpid()} {start}\n")
        self.assertEqual(self.install(OLD)[1][-1]["code"], "locked")
        shutil.rmtree(lock)

    def test_truncated_script_does_nothing(self):
        s = SCRIPT.read_bytes()
        for n in (len(s) // 3, len(s) // 2, len(s) - 40):
            p = subprocess.run([*self.shell, "-s", "--", "probe"], input=s[:n], capture_output=True, env=self.env)
            self.assertEqual(p.stdout, b"")
        self.assertFalse(self.share.exists())

    def test_fetch_text(self):
        Web.files["/m"] = '{"한글":1}\n'.encode()
        Web.files["/big"] = b"x" * (1 << 20)
        Web.files["/over"] = b"x" * ((1 << 20) + 1)
        for u in ("/m", "/big"):
            rc, out, _ = self.sh("fetch-text", "--url", self.base + u)
            self.assertEqual((rc, base64.b64decode(out[0]["base64"])), (0, Web.files[u]))
        self.assertEqual(self.sh("fetch-text", "--url", self.base + "/over")[1][0]["code"], "too_large")
        self.assertEqual(self.sh("fetch-text", "--url", self.base + "/none")[1][0]["code"], "download_failed")
        self.assertEqual(self.sh("fetch-text", "--url", "file:///etc/passwd")[1][0]["code"], "invalid_args")

    def test_bad_arguments(self):
        for v in ("../x", "", "-rf", "a b", "$(id)", ".hidden", "1/2"):
            self.assertEqual(self.sh("install", "--version", v, "--sha256", "0" * 64, "--size", "1", "--file", "/x")[1][-1]["code"], "invalid_args", v)
        self.assertEqual(self.sh("install", "--version")[1][-1]["code"], "invalid_args")
        self.assertEqual(self.install(OLD, src=("--file", "/없는 \"파일\""))[1][-1]["code"], "file_missing")

    def test_wget_only(self):
        # curl 이 없는 서버
        b = self.home / "bin"
        b.mkdir()
        for d in ("/usr/bin", "/bin"):
            for f in Path(d).iterdir():
                if f.name != "curl" and not (b / f.name).is_symlink():
                    (b / f.name).symlink_to(f)
        if not (b / "wget").exists():
            self.skipTest("wget 없음")
        env = {"PATH": str(b)}
        self.assertEqual(self.sh("probe", env=env)[1][0]["downloader"], "wget")
        Web.files["/m"] = b"abc"
        self.assertEqual(self.sh("fetch-text", "--url", self.base + "/m", env=env)[1][0]["base64"], "YWJj")
        self.good(self.install(NEW, src=("--url", self.base + "/new"), env=env))


if __name__ == "__main__":
    assert version(OLD) != version(NEW), "버전이 다른 두 파일이 필요합니다"
    suite = unittest.TestSuite()
    for s in SHELLS[int(sys.argv[3]):][:1] if len(sys.argv) > 3 else SHELLS:
        c = type("T_" + "_".join(s).replace("--", ""), (T,), {"shell": s})
        suite.addTests(unittest.defaultTestLoader.loadTestsFromTestCase(c))
    sys.exit(not unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful())
