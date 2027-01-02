#!/usr/bin/env python3
"""실제 SSH 로 하는 종단 시험. sshd.sh 로 만든 컨테이너에 bootstrap 으로 설치하고,
긴 작업 도중 SSH 를 끊었다가 다시 붙어 이어지는지 확인한다.
사용: e2e.py DIST_OLD DIST_NEW [--systemd | --no-linger]   (dist/v<버전> 폴더 두 개)
  --systemd    linger 가 켜진 systemd 서버
  --no-linger  systemd 는 있지만 linger 를 켤 수 없는 서버. 사용자 관리자가 내려갈 만큼 오래 끊는다"""
import base64, hashlib, json, os, shlex, signal, subprocess, sys, tempfile, threading, time, queue
from pathlib import Path

HERE = Path(__file__).resolve().parent
INSTALLER = (HERE / "../../installer").resolve()
SYSTEMD, NOLINGER = "--systemd" in sys.argv, "--no-linger" in sys.argv
TOKENS, AWAY = (4000, 20) if NOLINGER else (1500, 1.5)
OLD, NEW = (Path(a).resolve() for a in sys.argv[1:3])
NAME = "e2e-systemd" if SYSTEMD else "e2e-nolinger" if NOLINGER else "e2e"
T = "x86_64-unknown-linux-musl"
BRIDGE = ".local/share/tether/current/tether bridge"

def mock(doc):
    """가짜 모델의 설정. 0.1 서버와 지금 서버의 설정 모양이 다르다."""
    return (doc["profiles"] if doc["schema"] == 2 else doc["backends"])[0]["settings"]


def pick(doc):
    return {"profile_id": "mock-chat", "thinking": "low"} if doc["schema"] == 2 else {"catalog_id": "mock-chat", "effort": "low"}



def say(m):
    print(f"[{time.strftime('%H:%M:%S')}] {m}", flush=True)


def check(c, m):
    if not c:
        raise AssertionError(m)
    say(f"확인: {m}")


class Box:
    def __init__(self):
        subprocess.run([HERE / "sshd.sh", "stop", "--name", NAME], check=True)
        o = subprocess.run([HERE / "sshd.sh", "start", "--name", NAME, *(["--systemd", "--linger"] if SYSTEMD else ["--systemd"] if NOLINGER else [])], check=True, stdout=subprocess.PIPE)
        self.i = json.loads(o.stdout.splitlines()[-1])
        self.opt = ["-F", "/dev/null", "-i", self.i["key"], "-o", "IdentitiesOnly=yes", "-o", "IdentityAgent=none", "-o", "BatchMode=yes",
                    "-o", "StrictHostKeyChecking=yes", "-o", f"UserKnownHostsFile={self.i['known_hosts']}"]

    def ssh(self, cmd, *extra):
        return ["ssh", *self.opt, *extra, "-p", str(self.i["port"]), "dev@127.0.0.1", cmd]

    def run(self, cmd, inp=None, ok=True):
        p = subprocess.run(self.ssh(cmd), input=inp, capture_output=True, timeout=180)
        if ok and p.returncode:
            raise AssertionError(f"{cmd}: {p.returncode} {p.stdout.decode()} {p.stderr.decode()}")
        return p.stdout.decode()

    def boot(self, *args, ok=True):
        o = self.run("sh -s -- " + " ".join(shlex.quote(a) for a in args), (INSTALLER / "bootstrap.sh").read_bytes(), ok)
        return [json.loads(l) for l in o.splitlines()]

    def put(self, src, dst):
        subprocess.run(["sftp", *self.opt, "-b", "-", "-P", str(self.i["port"]), "dev@127.0.0.1"], input=f"put {src} {dst}\n", text=True, check=True, stdout=subprocess.DEVNULL)

    def get(self, src, dst):
        subprocess.run(["sftp", *self.opt, "-b", "-", "-P", str(self.i["port"]), "dev@127.0.0.1"], input=f"get {src} {dst}\n", text=True, check=True, stdout=subprocess.DEVNULL)


class Client:
    def __init__(self, box):
        self.p = subprocess.Popen(box.ssh(BRIDGE), stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        self.q, self.notes, self.id = queue.Queue(), [], 0
        threading.Thread(target=self.reader, daemon=True).start()
        self.hello = self.call("system.hello", client="e2e", client_version="0", protocol=1)

    def reader(self):
        for l in self.p.stdout:
            if l.endswith(b"\n"):
                self.q.put(json.loads(l))
        self.q.put(None)

    def recv(self, t=60):
        v = self.q.get(timeout=t)
        if v is None:
            raise EOFError
        return v

    def call(self, m, **p):
        self.id += 1
        self.p.stdin.write(json.dumps({"jsonrpc": "2.0", "id": self.id, "method": m, "params": p}).encode() + b"\n")
        self.p.stdin.flush()
        while True:
            v = self.recv()
            if v.get("id") == self.id:
                if "error" in v:
                    raise RuntimeError(v["error"])
                return v["result"]
            self.notes.append(v)

    def event(self):
        while True:
            v = self.notes.pop(0) if self.notes else self.recv()
            if v.get("method") == "event":
                return v["params"]

    def until(self, kind):
        out = []
        while not out or out[-1]["type"] != kind:
            out.append(self.event())
        return out

    def kill(self):
        self.p.send_signal(signal.SIGKILL)
        self.p.wait()


def art(d):
    m = json.loads((d / "manifest.json").read_text())
    return m, next(a for a in m["artifacts"] if a["target"] == T)


def main():
    box = Box()
    p = box.boot("probe")[0]
    check(p["target"] == T and p["installed_version"] is None and p["systemd_user"] == (SYSTEMD or NOLINGER) and p["linger"] == SYSTEMD, f"probe: {p}")

    for m in ("password", "keyboard-interactive"):
        r = subprocess.run(box.ssh("true", "-o", f"PreferredAuthentications={m}", "-o", "PubkeyAuthentication=no", "-v"), capture_output=True, text=True)
        check(r.returncode == 255 and "Authentications that can continue: publickey\n" in r.stderr.replace("\r", ""), f"{m} 인증은 거부되고 publickey 만 제시됨")

    subprocess.run([INSTALLER / "verify.sh", OLD], check=True, stderr=subprocess.DEVNULL)
    m, a = art(OLD)
    box.put(OLD / a["file"], "upload.bin")
    o = box.boot("install", "--version", m["version"], "--sha256", a["sha256"], "--size", str(a["size"]), "--file", "upload.bin")
    check(o[-1]["ok"], "SFTP 로 올린 파일 설치: " + ", ".join(f"{s['name']}={s['state']}" for s in o[:-1] if s["state"] != "start"))

    c = Client(box)
    check(c.hello["server_version"] == m["version"], "SSH bridge 로 hello")
    st = c.call("system.status")
    check(st["persistence"] == ("systemd-linger" if SYSTEMD else "background"), f"지속 방식: {st['persistence']} {st['warnings']}")

    d = c.call("config.get")
    mock(d["document"]).update(scenario="long", long_tokens=TOKENS, token_delay_ms=8)
    c.call("config.apply", base_revision=d["revision"], document=d["document"], restart="next_start")
    pr = c.call("project.create", name="e2e", path="~/proj", create_dir=True)
    t = c.call("thread.create", project_id=pr["id"], title=None)["id"]
    c.call("events.subscribe", thread_id=t, after_seq=0)
    start = dict(thread_id=t, client_id="e2e-1", text="긴 작업", **pick(d["document"]))
    turn = c.call("turn.start", **start)["turn_id"]
    ev = [c.event() for _ in range(12)]

    c.kill()
    say(f"SSH 클라이언트를 강제 종료함 (seq {ev[-1]['seq']})")
    time.sleep(AWAY)
    c = Client(box)
    check(c.call("turn.start", **start)["turn_id"] == turn, "재접속 후 같은 client_id 재전송은 같은 턴")
    th = c.call("thread.list", project_id=pr["id"], archived=False, limit=5, cursor=None)["items"][0]
    check(th["state"] == "running" and th["last_seq"] > ev[-1]["seq"] + 5, f"끊긴 동안에도 진행됨 (seq {ev[-1]['seq']} → {th['last_seq']})")
    c.call("events.subscribe", thread_id=t, after_seq=ev[-1]["seq"])
    ev += [c.event() for _ in range(10)]

    # 서버 쪽 sshd 세션을 모두 죽이는 경우
    subprocess.run(["podman", "exec", box.i["container"], "pkill", "-9", "-u", "dev", "sshd"], check=True)
    try:
        while True:
            c.recv(20)
    except EOFError:
        say("서버 쪽에서 SSH 세션을 끊음")
    c = Client(box)
    c.call("events.subscribe", thread_id=t, after_seq=ev[-1]["seq"])
    ev += [c.event() for _ in range(5)]

    # 서버에 로그인한 터미널에서 같은 세션을 이어 본다
    box.run("~/.local/bin/tether connections add 로컬 --workspace ~/proj")
    o = box.run("(sleep 1; echo 1; sleep 2; echo /quit; sleep 1) | ~/.local/bin/tether open 로컬")
    check("작업 중인 세션에 이어졌습니다" in o and "작업은 서버에서 계속됩니다" in o, "tether 명령으로 진행 중인 세션에 이어짐")

    m2, a2 = art(NEW)
    subprocess.run([INSTALLER / "verify.sh", NEW], check=True, stderr=subprocess.DEVNULL)
    box.run("mkdir -p www/v")
    for f in ("manifest.json", "manifest.json.sig", a2["file"]):
        box.put(NEW / f, f"www/v/{f}")
    subprocess.run(["podman", "exec", "-d", "-u", "dev", "-w", "/home/dev/www", box.i["container"], "python3", "-m", "http.server", "8099", "--bind", "127.0.0.1"], check=True, stdout=subprocess.DEVNULL)
    time.sleep(1)
    url = "http://127.0.0.1:8099/v/"
    b = base64.b64decode(box.boot("fetch-text", "--url", url + "manifest.json")[0]["base64"])
    check(b == (NEW / "manifest.json").read_bytes(), "fetch-text 로 받은 manifest 바이트가 서명 대상과 같음")
    up = ("install", "--version", m2["version"], "--sha256", a2["sha256"], "--size", str(a2["size"]), "--url", url + a2["file"])
    o = box.boot(*up, ok=False)
    check(o[-1]["code"] == "busy", "작업 중 업그레이드는 busy")

    ev += c.until("turn.completed")
    check([e["seq"] for e in ev] == list(range(1, len(ev) + 1)), f"이벤트 {len(ev)}개에 누락·중복 없음")
    full = [e["data"]["text"] for e in ev if e["type"] == "message.completed"][0]
    check("".join(e["data"]["text"] for e in ev if e["type"] == "message.delta") == full, "이어 붙인 delta 가 최종 본문과 같음")
    check(full.split() == [f"토큰{i}" for i in range(1, TOKENS + 1)], f"본문 {TOKENS}조각이 모두 순서대로 있음")
    check(ev[-1]["data"]["status"] == "completed", "턴 완료")

    # 승인 대기 중 끊김
    d = c.call("config.get")
    mock(d["document"]).update(scenario="tool_shell", shell_command="id -un; pwd", token_delay_ms=0)
    c.call("config.apply", base_revision=d["revision"], document=d["document"], restart="next_start")
    c.call("turn.start", thread_id=t, client_id="e2e-2", text="긴 작업", **pick(d["document"]))
    a = c.until("approval.requested")[-1]
    c.kill()
    c = Client(box)
    c.call("approval.respond", approval_id=a["data"]["approval_id"], decision="approve")
    c.call("events.subscribe", thread_id=t, after_seq=a["seq"])
    r = next(e for e in c.until("turn.completed") if e["type"] == "tool.completed")
    check(r["data"]["output"] == "dev\n/home/dev/proj\n", "끊긴 뒤 승인한 셸 도구 실행")

    # 이미지 미리보기를 SFTP 로 받기
    png = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")
    box.run("cat > proj/a.png", png)
    pv = c.call("file.preview", path="~/proj/a.png", max_edge=512)
    with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
        box.get(pv["preview_path"], tmp + "/p.jpg")
        check(Path(tmp, "p.jpg").read_bytes()[:3] == b"\xff\xd8\xff", "미리보기 JPEG 을 SFTP 로 받음")

    sid = c.hello["server_id"]
    c.kill()
    o = box.boot(*up)
    check(o[-1]["ok"], "HTTP 로 업그레이드")
    c = Client(box)
    check((c.hello["server_version"], c.hello["server_id"]) == (m2["version"], sid), "업그레이드 뒤 같은 서버 상태")
    c.call("events.subscribe", thread_id=t, after_seq=0)
    check([c.event() for _ in range(len(ev))] == ev, "업그레이드 뒤에도 기록이 그대로 재생됨")

    # 새 버전의 배포 실행 파일이 워크스페이스 밖 쓰기를 막는다
    d = c.call("config.get")
    sh = "echo in > in.txt; f=$(mktemp) && echo tmp-ok; for p in ~/esc /tmp/esc ~/.ssh/esc; do echo x > $p; done 2>/dev/null; systemd-run --user touch ~/esc 2>/dev/null; ls ~/esc /tmp/esc ~/.ssh/esc 2>/dev/null; cat in.txt"
    mock(d["document"]).update(scenario="tool_shell", shell_command=sh, token_delay_ms=0)
    c.call("config.apply", base_revision=d["revision"], document=d["document"], restart="next_start")
    c.call("turn.start", thread_id=t, client_id="e2e-box", text="쓰기", **pick(d["document"]))
    while (e := c.event())["type"] != "approval.requested" or e["turn_id"] in [x["turn_id"] for x in ev] or e["data"]["approval_id"] == a["data"]["approval_id"]:
        pass
    c.call("approval.respond", approval_id=e["data"]["approval_id"], decision="approve")
    r = next(e for e in c.until("turn.completed") if e["type"] == "tool.completed")
    check(r["data"]["output"] == "tmp-ok\nin\n", f"워크스페이스 밖에는 쓰지 못함: {r['data']['output']!r}")

    if SYSTEMD or NOLINGER:
        # 사용자 서비스 접근: 꺼져 있으면 막고, 켜면 실제 systemd 에 유닛을 만들어 돌린다
        def sh(n, on, cmd):
            c.call("project.update", id=pr["id"], approval_policy="full", user_services=on)
            d = c.call("config.get")
            mock(d["document"]).update(shell_command=cmd)
            c.call("config.apply", base_revision=d["revision"], document=d["document"], restart="next_start")
            c.call("turn.start", thread_id=t, client_id=n, text="서비스", **pick(d["document"]))
            return next(e for e in c.until("turn.completed") if e["type"] == "tool.completed")["data"]
        r = sh("svc-off", False, "systemctl --user is-active default.target")
        check(not r["ok"] and "connect" in r["output"], f"꺼져 있으면 systemctl --user 를 못 씀: {r['output']!r}")
        unit = "[Service]\\nExecStart=/bin/sh -c 'echo svc-hello; exec sleep 300'\\n[Install]\\nWantedBy=default.target\\n"
        r = sh("svc-on", True, f'printf "{unit}" > ~/.config/systemd/user/demo.service && systemctl --user daemon-reload && systemctl --user enable --now demo 2>/dev/null; sleep 1; systemctl --user is-active demo; systemctl --user is-enabled demo; systemctl --user status demo | grep -c svc-hello; echo x > ~/esc || echo blocked')
        check(r["output"].startswith("active\nenabled\n") and "blocked" in r["output"], f"켜면 서비스를 만들고 실행함: {r['output']!r}")
        r = sh("svc-off2", False, "systemctl --user stop demo; echo rc=$?")
        check("rc=0" not in r["output"] and box.run("XDG_RUNTIME_DIR=/run/user/$(id -u) systemctl --user is-active demo") == "active\n", "끄면 다시 막히고 서비스는 계속 돎")
        box.run("XDG_RUNTIME_DIR=/run/user/$(id -u) systemctl --user disable --now demo")

    fake = b"#!/bin/sh\n[ \"$1\" = version ] && echo '{\"version\":\"9.9.9\"}' && exit 0\nexit 1\n"
    box.run("cat > fake", fake)
    o = box.boot("install", "--version", "9.9.9", "--sha256", hashlib.sha256(fake).hexdigest(), "--size", str(len(fake)), "--file", "fake", ok=False)
    check(o[-1]["code"] == "health_failed" and o[-1]["rolled_back"], "고장 난 버전은 되돌림")
    check(Client(box).hello["server_version"] == m2["version"], "되돌린 뒤 정상 접속")
    lst = subprocess.run(["podman", "exec", box.i["container"], "sh", "-c", "for p in $(pgrep -x tether); do ls -l /proc/$p/fd; done; cat /proc/net/tcp /proc/net/tcp6"], capture_output=True, text=True).stdout
    listen = [l.split()[1].split(":")[1] for l in lst.splitlines() if len(l.split()) > 3 and l.split()[3] == "0A"]
    check(set(listen) <= {"0016", "1FA3"}, f"데몬이 TCP 포트를 열지 않음 (LISTEN: {sorted(set(int(x, 16) for x in listen))})")

    if SYSTEMD:
        s = box.run("XDG_RUNTIME_DIR=/run/user/$(id -u) systemctl --user show tether.service -p ActiveState,MainPID,UnitFileState")
        check("ActiveState=active" in s and "UnitFileState=enabled" in s, "systemd 사용자 서비스로 실행 중: " + s.replace("\n", " "))
        pid = s.split("MainPID=")[1].split()[0]
        box.run(f"kill -9 {pid}")
        time.sleep(4)
        n = box.run("XDG_RUNTIME_DIR=/run/user/$(id -u) systemctl --user show tether.service -p MainPID --value").strip()
        check(n not in ("0", pid), f"강제 종료 뒤 systemd 가 다시 시작 ({pid} → {n})")
        check(Client(box).hello["server_id"] == sid, "재시작 뒤 접속")
    say("E2E 통과")


try:
    main()
except BaseException:
    print(subprocess.run(["podman", "exec", f"tether-test-sshd-{NAME}", "sh", "-c", "tail -30 /home/dev/.local/state/tether/daemon.log; journalctl -n 30 --no-pager 2>/dev/null"], capture_output=True, text=True).stdout, file=sys.stderr)
    raise
finally:
    if "--keep" not in sys.argv:
        subprocess.run([HERE / "sshd.sh", "stop", "--name", NAME])
