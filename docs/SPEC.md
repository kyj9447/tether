# Tether v1 계약 문서 (서버·앱 공통)

SSH 전용 로컬 모델 코딩 에이전트. 앱은 인터페이스이고 대화·도구 실행은 서버 데몬이 맡는다.
이 문서가 유일한 계약이다. 바꿔야 하면 임의로 바꾸지 말고 조정자에게 제안한다.

## 1. 불변 조건
- 앱과 서버의 연결은 SSH뿐이다. 데몬은 TCP 포트를 열지 않는다. 포트 포워딩도 쓰지 않는다.
- SSH 인증은 publickey 만. password / keyboard-interactive 는 코드·설정·UI 어디에도 없다.
- 호스트 키: 첫 접속 때 SHA256 지문을 사용자가 확인, 이후 변경되면 차단.
- sudo 미사용. 모두 사용자 홈에 설치. 푸시 알림 없음.
- SSH 가 끊겨도 작업은 계속된다. 재접속하면 누락·중복 없이 이어진다.
- 모델이 꺼져 있어도 모든 설정과 검사가 된다.
- 비밀값은 서버에만 저장하고 API 로 다시 내보내지 않는다. 로그에도 남기지 않는다.

## 2. 서버 배치
- 실행 파일 하나 `tether`: 하위 명령 `daemon`, `bridge`, `cli`, `version --json`.
- 설치: `~/.local/share/tether/versions/<ver>/tether`, 링크 `~/.local/share/tether/current`.
- 상태: `~/.local/state/tether/` (0700): `tether.db`(SQLite WAL), `daemon.sock`(0600), `secrets.json`(0600), `previews/`, `daemon.log`.
- `TETHER_HOME` 이 있으면 설치는 `$TETHER_HOME/share`, 상태는 `$TETHER_HOME/state` (시험용).
- 소켓은 SO_PEERCRED 로 같은 UID 만 허용. `bridge` 는 데몬이 없으면 시작(중복 시작 잠금)하고 stdio 와 소켓을 중계한다.
- systemd 사용자 서비스가 되면 `tether.service` 로, 아니면 새 세션의 백그라운드 프로세스로 실행.

## 3. 전송
SSH exec 채널에서 `~/.local/share/tether/current/tether bridge`.
JSON-RPC 2.0, UTF-8, 한 줄에 JSON 하나(NDJSON), 줄당 최대 4 MiB. stdout 은 프로토콜 전용, 진단은 stderr.
요청 id 는 정수. 서버→앱은 응답과 알림뿐이다. 앱은 모르는 필드·이벤트를 무시한다. 시각은 epoch ms 정수, ID 는 문자열.
파일 원본은 JSON 으로 보내지 않는다. 같은 SSH 연결의 SFTP 로 받는다.

오류 `error.data.kind`: `invalid_params`, `not_found`, `conflict`, `validation_failed`, `backend_unavailable`, `busy`, `unsupported_protocol`, `internal`.
`validation_failed` 는 `error.data.issues` 포함.

## 4. 메서드
모든 params 와 result 는 객체.

### system
- `system.hello {client, client_version, protocol:1}` → `{protocol:1, server_version, server_id, active_turns, capabilities:[string]}`. 첫 요청이어야 한다. 아니면 `unsupported_protocol`.
  - 프로토콜이 다르면 `unsupported_protocol`, 앱(`client:"tether-android"`)이 서버보다 낮은 버전이면 `client_outdated` 로 거절한다. 오류 `data` 에 `{protocol, server_version, update_url}` 를 담는다. 앱은 업데이트 링크를 보여 주고 다시 시도하지 않는다. 거절해도 서버의 작업은 계속된다.
  - 서버가 앱보다 낮으면 그대로 연결하고, 앱이 `system.update` 를 부른다.
  - 0.1.2 이하 서버에는 이 검사와 `active_turns`, 오류 부가 정보, `system.update` 가 없다.
- `system.update {}` → `{}`: 정기 확인을 기다리지 않고 지금 업데이트를 확인한다. 작업이 있으면 끝난 뒤 바꾼다.
- `system.status {}` → `{uptime_ms, active_turns, persistence:"systemd-linger"|"systemd"|"background", warnings:[string], update:{state:"idle"|"checking"|"current"|"downloading"|"waiting"|"installing"|"failed"|"disabled", version|null, error|null, checked_at|null}, memory:{total,available}, gpus:[{name,total,used}]}` (바이트, 모르면 null)

**정기 업데이트.** 설치된 데몬은 시작 2분 뒤와 그 뒤 6시간마다 최신 릴리스의 `manifest.json` 을 받아 서명을 확인한다. 더 높은 버전이면 파일을 받아 해시를 확인하고, 실행 중인 턴과 접속이 모두 없을 때 `bootstrap.sh` 로 전환한다(앱이 요청했거나 24시간을 기다렸으면 접속은 따지지 않는다). 버전을 낮추지 않으며, 전환에 실패해 되돌린 버전은 24시간 뒤에 다시 시도한다. 상태 폴더에 `no-auto-update` 파일을 두면 끈다.

### 설정
- `adapter.list {}` → `{adapters:[Adapter]}`
- `config.get {}` → `{revision, document:Config, pending_restart:[backend_id]}`
- `config.validate {document}` → `{ok, issues:[Issue], plan:Plan}`
- `config.apply {base_revision, document, restart:"next_start"|"now"}` → `{revision, plan:Plan}`. base_revision 이 다르면 `conflict`. `now` 인데 영향 작업이 있으면 `busy`; `force:true` 면 그 작업을 중단하고 진행.
- `config.history {limit}` → `{items:[{revision, created_at, summary}]}`
- `config.rollback {revision, restart}` → apply 와 같음. 새 revision 을 만든다.
- `secret.set {name, value}` → `{}`; `secret.list {}` → `{names:[string]}`; `secret.delete {name}` → `{}` (사용 중이면 `conflict`)

Issue = `{path:"/backends/0/url" (JSON pointer), severity:"error"|"warning", code, message(한국어)}`
Plan = `{immediate:[pointer], restart_required:[{backend_id, pointers:[pointer]}], affected_turns:int, memory:[{backend_id, estimated_bytes|null, basis(한국어)}]}`

### 백엔드
- `backend.status {}` → `{items:[{id, state:"stopped"|"starting"|"ready"|"stopping"|"failed"|"unknown", pid|null, error|null, since, active_turns}]}`
- `backend.start {id}`, `backend.stop {id, force}` → `{state}` (managed 만. 아니면 `conflict`)
- `backend.test {id, catalog_id|null, level:"config"|"connect"|"inference"}` → `{ok, steps:[{name, ok, detail, elapsed_ms}]}`. `config` 는 모델이 꺼져 있어도 성공할 수 있다. 접속 못 하면 RPC 오류가 아니라 ok:false.
- `backend.logs {id, limit}` → `{lines:[string]}`

### 엔진과 모델
엔진은 `llama_cpp`, `halogen`, `snowllm` 으로 정해져 있고 설치 스크립트는 실행 파일에 들어 있다. 모델은 Hugging Face 에서만 받는다. 이름·주소·실행 파일을 직접 적는 항목은 없다.
- `engine.list {}` → `{items:[{id, name, description, homepage, source, license, need_gib, supported, reason?, hint?, variants:[string], recommended, installed:{version, variant}|null, latest|null, models}]}`
- `engine.install {id, variant?}` → `{job:Job}`. 이미 있으면 최신 버전으로 바꾼다.
- `engine.remove {id}` → `{}` (쓰는 모델이 있으면 `conflict`)
- `model.search {engine, query, cursor?}` → `{items:[{id, name, author, downloads, likes, gated, tools}], next_cursor}`. `snowllm` 은 설치된 패키지에 든 목록이라 엔진을 먼저 설치해야 한다.
- `model.files {engine, id}` → `{id, url, license, gated, context, tools, variants:[{id, label, bytes, fit:"ok"|"busy"|"no", recommended, installed}]}`
- `model.install {engine, id, variant}` → `{job:Job}`. 엔진이 없으면 먼저 설치하고, 다 받으면 백엔드와 카탈로그에 등록한다.
- `model.list {}` → `{items:[{key, engine, id, variant, name, bytes, ready, catalog_id|null}]}`; `model.remove {key, force}` → `{}` (파일과 설정을 함께 지운다. 작업 중이면 `busy`)
- `job.list {}` → `{items:[Job]}`; `job.cancel {id}`, `job.retry {id}`. 한 번에 하나씩 실행하고, 데몬이 재시작하면 받던 곳부터 잇는다. 바뀔 때마다 `job.changed` 알림을 보낸다.
- Job = `{id, kind:"engine"|"model", title, params, state:"queued"|"running"|"done"|"failed"|"cancelled", step, done, total, error|null, log:[string], created_at}`
- 동의가 필요한 모델은 비밀값 `hf_token` 을 쓴다.

### 프로젝트
- `project.list {}` → `{items:[Project]}`; `project.create {name, path, create_dir}` → Project; `project.update {id, name?, approval_policy?, default_catalog_id?, default_effort?, instructions?}` → Project; `project.delete {id}` → `{}` (파일은 지우지 않음)
- Project = `{id, name, path, approval_policy:"ask"|"auto_edit"|"full", default_catalog_id|null, default_effort|null, instructions, git:{branch, dirty}|null, created_at}`. 기본 정책은 `ask`.
- `fs.list {path}` → `{path, parent|null, entries:[{name, path, kind:"dir"|"file"|"link", size, modified_at}], truncated}`. path 생략 시 홈.
- `file.preview {path, max_edge}` → `{preview_path, width, height, original_width, original_height, original_size}`. 서버가 축소 JPEG 을 캐시에 만들고 앱은 SFTP 로 받는다. 원본 픽셀 수 제한 필수.

### 대화
- `thread.list {project_id|null, archived, limit, cursor|null}` → `{items:[Thread], next_cursor|null}`
- `thread.create {project_id, title|null}` → Thread; `thread.update {id, title?, archived?}` → Thread; `thread.delete {id}` → `{}`
- Thread = `{id, project_id, title, state:"idle"|"running"|"waiting_approval", last_seq, updated_at, catalog_id|null, effort|null, archived}`
- `turn.start {thread_id, client_id, text, catalog_id, effort}` → `{turn_id}`. 같은 (thread_id, client_id) 재전송은 기존 turn_id 를 반환. 실행 중이면 `busy`.
- `turn.interrupt {thread_id}` → `{}`
- `approval.respond {approval_id, decision:"approve"|"approve_for_turn"|"deny"}` → `{}`. 이미 처리됐으면 `conflict`.
- `events.subscribe {thread_id, after_seq}` → `{last_seq}`. after_seq 다음 저장 이벤트부터 순서대로 보내고 이어서 실시간으로 보낸다. 경계에서 누락·중복이 없어야 한다. `events.unsubscribe {thread_id}` → `{}`.
- `threads.watch {}` → `{}`: 이후 목록 변화를 `thread.changed` 알림 `{thread:Thread}` 으로 받는다.

## 5. 이벤트
알림 method `event`, params `{thread_id, seq, at, turn_id|null, type, data}`. seq 는 대화별 1부터 빈틈없이 증가하며 저장 후 전송한다.
- `turn.started {text, catalog_id, effort, client_id}`
- `message.delta {item_id, text}` (서버가 50~100ms 로 묶음), `message.completed {item_id, text}` (전체 본문이 최종)
- `reasoning.delta {item_id, text}`, `reasoning.completed {item_id, text}`
- `tool.started {item_id, name, arguments, summary}`, `tool.output {item_id, text}`, `tool.completed {item_id, ok, exit_code|null, output, truncated, diff|null}`
- `approval.requested {approval_id, item_id, name, summary, arguments}`, `approval.resolved {approval_id, decision}`
- `context.compacted {before_tokens, after_tokens}`
- `turn.completed {status:"completed"|"interrupted"|"failed", error|null, usage:{input_tokens, output_tokens}|null}`
데몬이 재시작되면 실행 중이던 턴은 `failed`(error "데몬 재시작")로 마감한다. 도구를 자동으로 다시 실행하지 않는다.

## 6. Config 문서
```json
{
  "schema": 1,
  "default_catalog_id": "qwen",
  "backends": [
    {"id":"qwen","name":"Qwen3.5-4B Q4_K_M","adapter":"llama_cpp","settings":{
      "model_path":"/home/me/.local/share/tether/models/qwen/m.gguf","slots":1,"context_per_slot":65536,
      "gpu_layers":-1,"cache_type_k":"f16","cache_type_v":"f16","auto_start":true,"idle_stop_s":0}}
  ],
  "catalog": [
    {"id":"qwen","name":"Qwen3.5-4B Q4_K_M","description":"","backend_id":"qwen","model":"qwen",
     "order":0,"hidden":false,"capabilities":{"tools":true,"images":false,"reasoning":true},
     "default_effort":"low",
     "efforts":[{"id":"low","label":"낮음","context_limit":32768,"max_output_tokens":8192,"compact_at":24576,"params":{}}],
     "sampling":{"temperature":null,"top_p":null},"instructions":""}
  ]
}
```
새로 설치하면 `backends` 와 `catalog` 가 비어 있고 `default_catalog_id` 는 null 이다.
어댑터는 엔진과 같다: `llama_cpp`, `halogen`, `snowllm`. 0.1.3 까지의 `mock`, `openai`, `llama_server`, `command` 는 데몬이 처음 켜질 때 그것을 쓰던 모델과 비밀값까지 함께 지운다.
자동 시험은 환경 변수 `TETHER_TEST_ADAPTERS` 가 있을 때만 `mock`, `openai`, `command` 를 쓴다. 제품에서는 나타나지 않는다.
관리형 모델 엔진이 127.0.0.1 에 여는 포트는 엔진 내부용이며 앱 연결에 쓰지 않는다.

검사 규칙(최소): ID 형식·중복·참조, URL, 실행 파일·모델 파일 존재, 포트 충돌, `context_limit` ≤ 슬롯당 컨텍스트(알 수 있을 때), `max_output_tokens` < `context_limit`, `compact_at` < `context_limit`, 없는 비밀값, 예상 메모리 초과(warning). effort 별 컨텍스트는 요청 상한이지 메모리 예약이 아니다.

Adapter = `{id, name, managed, description, fields:[Field]}`
Field = `{key, label, help, type:"string"|"int"|"float"|"bool"|"enum"|"path"|"fixed"|"secret"|"string_list"|"string_map", required, default, options:[{value,label}]|null, min|null, max|null, apply:"immediate"|"restart", group}`
`fixed` 는 설치가 정하는 값이라 앱은 보여 주기만 한다. 앱은 이 정보로 백엔드 설정 화면을 만든다. 앱에 어댑터별 화면을 고정하지 않는다.

시험용 mock scenario: `echo`, `markdown`, `tool_read`, `tool_shell`, `tool_edit`, `long`(긴 출력), `error`, `disconnect`(스트림 중단).

## 7. 도구와 권한
도구: `read_file`, `list_files`, `search`, `write_file`, `edit_file`, `shell`.
파일 도구는 심볼릭 링크를 풀어서 프로젝트 밖이면 거부. `shell` 은 프로젝트에서 실행되지만 사용자 권한 전체를 가진다. UI 도 이를 숨기지 않는다.
`ask`: 쓰기·편집·shell 승인. `auto_edit`: shell 만 승인. `full`: 승인 없음. 중단하면 자식 프로세스 그룹까지 종료.

## 8. 설치
`installer/bootstrap.sh` (POSIX sh, 서버 담당 작성, 앱 자산에 복사). 앱이 `sh -s -- <명령>` 의 stdin 으로 보낸다. stdout 은 NDJSON.
- `probe` → `{"type":"probe","os","arch","target":"x86_64-unknown-linux-musl"|"aarch64-unknown-linux-musl"|null,"home","downloader":"curl"|"wget"|null,"sha256":bool,"systemd_user":bool,"linger":bool,"free_bytes","installed_version":string|null}`
- `fetch-text --url URL` → `{"type":"text","base64"}` (휴대폰이 못 받을 때 manifest 용, 1 MiB 제한)
- `install --version V --sha256 H --size N (--url URL | --file PATH)` → `{"type":"step","name":"download"|"verify"|"unpack"|"activate"|"start"|"health","state":"start"|"ok"|"error","message"}` ..., 마지막 `{"type":"result","ok",...}`
- 단계는 멱등이고 재실행하면 이어진다. 활성 턴이 있으면 전환하지 않고 `busy`. health 실패 시 이전 버전으로 되돌린다.

릴리스: `<base>/v<ver>/manifest.json`, `manifest.json.sig`(manifest 바이트의 Ed25519 서명, base64), `tether-<target>`.
manifest = `{"schema":1,"version","protocol":1,"artifacts":[{"target","file","sha256","size"}]}`
앱이 내장 공개키로 서명을 확인한 뒤 sha256 을 스크립트에 넘긴다. 저장소 주소는 앱의 빌드 설정값(`tether.releaseBaseUrl`)이며 기본은 `https://github.com/kyj9447/tether/releases/download` 이다. 비어 있으면 SFTP 설치만 사용한다. SFTP 경로도 서명된 manifest 를 확인한다.
정식 릴리스의 공개키는 `installer/release-signing.pub`, 개인키는 저장소 밖에만 둔다. 개발용 서명 개인키는 저장소 밖 `~/.config/tether-dev/` (0600). 공개키는 `installer/dev-signing.pub` (원시 32바이트 base64).

## 9. 구현 중 확정한 추가 항목
호환되는 추가이며, 앱은 없는 경우도 처리한다.
- `system.shutdown {force}`; `approval.requested.diff`; `approval.resolved.reason`; `fs.list` 링크의 `target_kind`; 삭제된 대화의 `thread.changed` 에 `deleted:true`.
- 설치 결과의 `code`, `message`, `version`, `rolled_back`. code: `busy`, `hash_mismatch`, `size_mismatch`, `health_failed`, `download_failed`, `locked`, `no_space`, `version_mismatch`, `stop_failed`, `file_missing`, `no_downloader`, `invalid_args`, `too_large`, `no_sha256`, `internal`.
- systemd 사용자 서비스는 linger 가 켜져 있을 때만 쓴다. 아니면 백그라운드로 실행한다.
- `approve_for_turn` 은 그 턴의 같은 이름 도구에만 적용한다.
- `gpu_layers:-1` 은 엔진 기본값.
- `config.rollback.base_revision` 은 선택. `project.update` 의 null 은 해제, 생략은 유지.
- 출력 한도 도달과 빈 응답은 `failed`. 꺼진 관리형 백엔드는 `auto_start` 가 없으면 `backend_unavailable`.
- 프로젝트의 `AGENTS.md` 를 지침에 자동으로 포함한다.
