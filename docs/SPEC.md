# Tether v1 계약 문서 (서버·앱 공통)

로컬 모델 코딩 에이전트. 앱은 SSH 로, 터미널 클라이언트는 같은 리눅스 계정에서 바로 접속한다. 둘 다 인터페이스이고 대화·도구 실행은 서버 데몬이 맡는다.
이 문서가 유일한 계약이다. 서버 0.2.0 기준이며, 앱이 서버보다 낮으면 접속을 거절하므로 앱은 자기보다 낮은 서버만 배려하면 된다.

구조: SSH 연결 1 : N 백엔드 1 : N 모델 1 : N 프로파일. SSH 연결 1 : N 워크스페이스(`project`) 1 : N 세션(`thread`). 세션은 프로파일과 thinking 을 골라 대화한다.

## 1. 불변 조건
- 밖에서 들어오는 연결은 SSH뿐이다. 서버 안에서는 같은 계정의 프로그램만 유닉스 소켓으로 접속한다. 데몬은 TCP 포트를 열지 않는다. 포트 포워딩도 쓰지 않는다.
- SSH 인증은 publickey 만. password / keyboard-interactive 는 코드·설정·UI 어디에도 없다.
- 호스트 키: 첫 접속 때 SHA256 지문을 사용자가 확인, 이후 변경되면 차단.
- 앱, 데몬, 설치 스크립트는 관리자 권한을 쓰지 않고 암호를 묻지 않는다. 모두 사용자 홈에 설치. 푸시 알림 없음.
- 관리자가 미리 해 둘 일(공개키, 장치 권한, 메모리 고정, 시스템 패키지, linger)은 README 의 "서버 사전 준비" 에 있다. 앱은 무엇이 빠졌는지와 그 링크만 보여 준다.
- SSH 가 끊겨도 작업은 계속된다. 재접속하면 누락·중복 없이 이어진다.
- 모델이 꺼져 있어도 모든 설정과 검사가 된다.
- 비밀값은 서버에만 저장하고 API 로 다시 내보내지 않는다. 로그에도 남기지 않는다.

## 2. 서버 배치
- 실행 파일 하나 `tether`: 하위 명령 `daemon`, `bridge`, `open`, `connections`, `cli`, `version --json`. 설치된 데몬은 시작할 때 `~/.local/bin/tether` 링크를 만든다(이미 있으면 그대로 둔다).
- 설치: `~/.local/share/tether/versions/<ver>/tether`, 링크 `~/.local/share/tether/current`.
- 상태: `~/.local/state/tether/` (0700): `tether.db`(SQLite WAL), `daemon.sock`(0600), `secrets.json`(0600), `previews/`, `daemon.log`.
- `TETHER_HOME` 이 있으면 설치는 `$TETHER_HOME/share`, 상태는 `$TETHER_HOME/state` (시험용).
- 소켓은 SO_PEERCRED 로 같은 UID 만 허용. `bridge` 는 데몬이 없으면 시작(중복 시작 잠금)하고 stdio 와 소켓을 중계한다.
- systemd 사용자 서비스가 되면 `tether.service` 로, 아니면 새 세션의 백그라운드 프로세스로 실행.

### 로컬 연결 프로파일
`~/.config/tether/connections.json` (0600, `TETHER_HOME` 이 있으면 `$TETHER_HOME/config/`). 터미널 클라이언트만 쓰며 데몬은 읽지 않는다.
`{schema:1, last:name|null, connections:[{name, kind:"local", workspace:path|null, profile:별명|ID|null, thinking|null}]}`
- `kind` 는 지금 `local` 뿐이다. 이 계정의 소켓에 접속한다는 뜻이고, 다른 계정의 Tether 에는 접속할 수 없다.
- 이름은 대소문자를 무시하고 겹칠 수 없다. 모르는 항목과 종류는 지우지 않고 보존하며, 모르는 종류는 열지 않는다.
- `workspace` 가 있으면 열 때 바로 들어간다. `profile` 과 `thinking` 은 새 세션의 첫 선택이고, 기존 세션은 쓰던 것을 따른다.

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
- `system.status {}` → `{uptime_ms, active_turns, persistence:"systemd-linger"|"systemd"|"background", warnings:[string], update:{state:"idle"|"checking"|"current"|"downloading"|"waiting"|"installing"|"failed"|"disabled", version|null, error|null, checked_at|null}, memory:{total,available}, gpus:[Gpu]}` (바이트, 모르면 null)
- `host.info {}` → `{hostname, os, kernel, arch, cpu, threads, memory:int, gpus:[Gpu], npu:{name, percent}|null, disk:{path, total, free}}`
- `system.monitor {}` → `{at, cpu:percent|null, memory:{total, available, tether, daemon}, gpus:[Gpu], npu, disk, instances:[Instance], media:{memory}|null}`. `memory.tether` 는 Tether 가 쓰는 전부(모델, 이미지 생성, 데몬).
  - Gpu = `{name, integrated, total, used, shared_total, shared_used, percent}`. 내장 GPU 의 `total` 은 전용 할당(UMA), `shared_*` 는 RAM 에서 빌리는 몫이다.
  - Instance = `{id, name, profiles:[별명], model, engine, device:"auto"|"gpu"|"cpu"|"npu", state, active_turns, memory:{total, model, kv, other, measured, split_measured}}`. `measured` 가 거짓이면 설정으로 계산한 추정치, `split_measured` 가 거짓이면 모델과 KV 의 구분만 추정치다.

**정기 업데이트.** 설치된 데몬은 시작 2분 뒤와 그 뒤 6시간마다 최신 릴리스의 `manifest.json` 을 받아 서명을 확인한다. 더 높은 버전이면 파일을 받아 해시를 확인하고, 실행 중인 턴과 접속이 모두 없을 때 `bootstrap.sh` 로 전환한다(앱이 요청했거나 24시간을 기다렸으면 접속은 따지지 않는다). 버전을 낮추지 않으며, 전환에 실패해 되돌린 버전은 24시간 뒤에 다시 시도한다. 상태 폴더에 `no-auto-update` 파일을 두면 끈다.

### 설정
- `adapter.list {}` → `{adapters:[Adapter]}`
- `config.get {}` → `{revision, document:Config, pending_restart:[profile_id]}`
- `config.validate {document}` → `{ok, issues:[Issue], plan:Plan}`
- `config.apply {base_revision, document, restart:"next_start"|"now"}` → `{revision, plan:Plan}`. base_revision 이 다르면 `conflict`. `now` 인데 영향 작업이 있으면 `busy`; `force:true` 면 그 작업을 중단하고 진행.
- `config.history {limit}` → `{items:[{revision, created_at, summary}]}`
- `config.rollback {revision, restart}` → apply 와 같음. 새 revision 을 만든다.
- `secret.set {name, value}` → `{}`; `secret.list {}` → `{names:[string]}`; `secret.delete {name}` → `{}` (사용 중이면 `conflict`)

Issue = `{path:"/profiles/0/settings/slots" (JSON pointer), severity:"error"|"warning", code, message(한국어)}`
Plan = `{immediate:[pointer], restart_required:[{profile_id, pointers:[pointer]}], affected_turns:int, memory:[{profile_id, estimated_bytes|null, basis(한국어)}]}`

### 프로파일 실행
같은 모델을 같은 실행 조건으로 쓰는 프로파일은 메모리에 한 번만 올린다. 그때 `instance` 가 같다.
- `profile.status {}` → `{items:[{id, instance, state:"stopped"|"starting"|"ready"|"stopping"|"failed"|"unknown", pid|null, error|null, since, active_turns}]}`
- `profile.start {id}`, `profile.stop {id, force}` → `{state}`. 메모리가 모자라면 쉬고 있는 다른 모델을 먼저 내린다.
- `profile.test {id, level:"config"|"connect"|"inference"}` → `{ok, steps:[{name, ok, detail, elapsed_ms}]}`. `config` 는 모델이 꺼져 있어도 성공할 수 있다. 접속 못 하면 RPC 오류가 아니라 ok:false.
- `profile.logs {id, limit}` → `{lines:[string]}`

### 백엔드와 모델
백엔드는 `llama_cpp`, `halogen`, `snowllm`, `strata`, `flm`(NPU), `sdcpp`(이미지·영상)로, 배포처는 `huggingface`, `modelscope` 로 정해져 있다. 설치 스크립트는 실행 파일에 들어 있다. 이름·주소·실행 파일을 직접 적는 항목은 없다.
- `engine.list {}` → `{items:[{id, name, description, homepage, source, license, need_gib, media, supported, reason|null, prepare:bool, warning|null, variants:[string], recommended, installed:{version, variant}|null, latest|null, models}]}`. `reason` 은 이 호스트에서 쓸 수 없는 이유다. `variants` 와 `latest` 는 받을 파일이 모두 공개된 것만 나오며, 하나도 없으면 `supported` 가 false 다. `prepare` 가 true 면 서버 사전 준비로 풀리며, `supported` 도 true 면 지금은 CPU 로만 쓸 수 있다는 뜻이다.
- `engine.install {id, variant?}` → `{job:Job}`. 이미 있으면 최신 버전으로 바꾼다.
- `engine.remove {id}` → `{}` (쓰는 모델이 있으면 `conflict`)
- `model.search {engine, query, cursor?}` → `{items:[{id, name, author, source, downloads, likes, updated_at, gated, official, tools|null, params:int|null, fit|null}], next_cursor, warnings:[string]}`. 그 백엔드가 지원하는 배포처를 모두 찾아 섞는다. 호스트 메모리에 들어가지 않는 모델은 뺀다. 한 배포처가 실패하면 나머지만 주고 `warnings` 에 적는다. `sdcpp` 는 추천 모델을 먼저 주고 이어서 Hugging Face 를 찾는다. `snowllm`, `strata`, `flm` 는 정해진 목록이며, `snowllm` 과 `strata` 는 설치해야 목록을 볼 수 있다.
- `model.files {engine, source, id}` → `{engine, source, id, url, license, gated, context|null, tools, vision, hidden, variants:[{id, label, bytes, fit:"ok"|"busy"|"slow", recommended, installed}]}`. `slow` 는 메모리에 다 들어가지 않아 일부를 디스크에서 읽는다는 뜻이며 `strata` 만 쓴다. `hidden` 은 메모리보다 커서 뺀 수.
- `model.install {engine, source, id, variant}` → `{job:Job}`. 백엔드가 없으면 먼저 설치하고, 다 받으면 모델과 기본 프로파일을 등록한다.
- `sdcpp` 는 모델을 직접 구성할 수 있다.
  - `model.files` 에 `family` 를 주면 그 계열로 계산한다. 추천 모델이 아니면 답에 `family`(짐작, 없으면 null), `families`(고를 수 있는 계열), `parts`(함께 쓰는 파일과 기본값)가 있다. 설치한 변형에는 설치할 때 고른 `parts` 가 있다.
  - `model.install` 의 `family` 와 `parts` 로 계열과 텍스트 인코더·VAE 를 정한다. 생략하면 전에 설치한 값, 없으면 기본값이다. 이미 받은 모델에 다시 부르면 바뀐 파일만 받는다.
  - `model.search` 와 `model.files` 의 `kind:"part"|"lora"` 는 함께 쓰는 파일이나 LoRA 로 쓸 파일을 찾는다.
  - 받는 파일은 `.safetensors` 와 `.gguf` 뿐이다(LoRA 는 `.safetensors`).
  - 직접 구성한 모델의 `models[].model` 은 저장소가 아니라 계열 id 다.
- `lora.list {}` → `{items:[{id, name, repo, file, family, trigger, bytes}]}`(`trigger` 는 배포 페이지에 적힌 호출어로, 쓸 때 지시 앞에 자동으로 붙는다), `lora.install {id, path}` → `{job:Job}`, `lora.remove {id}` → `{}` (쓰던 프로파일에서도 뺀다)
- `media.trial {id}` → `{job:Job}`. 이미지·영상 프로파일로 작은 결과물을 하나 만든다. 끝나면 Job 의 `result` 가 `{path, image, kind, elapsed_ms}` 다.
- 내용(SHA-256)이 같은 파일은 다시 받지 않고 하드 링크로 함께 쓴다. 어느 백엔드, 배포처로 받았는지는 따지지 않으며, 읽을 수 있으면 같은 호스트의 다른 계정이 공유한 파일도 쓴다.
- `model.list {}` → `{items:[{key, engine, source, id, variant, name, bytes, ready, profiles:[profile_id]}]}`; `model.remove {key, force}` → `{}` (파일, 모델, 프로파일을 함께 지운다. 작업 중이면 `busy`)
- `job.list {}` → `{items:[Job]}`; `job.cancel {id}`, `job.retry {id}`. 설치와 내려받기는 한 번에 하나씩 실행하고(시험 실행은 기다리지 않고 따로 하나씩), 데몬이 재시작하면 받던 곳부터 잇는다. 바뀔 때마다 `job.changed` 알림을 보낸다.
- Job = `{id, kind:"engine"|"model"|"lora"|"trial", title, params, state:"queued"|"running"|"done"|"failed"|"cancelled", step, done, total, error|null, result|null, log:[string], created_at}`
- 동의가 필요한 모델은 비밀값 `hf_token` 을 쓴다.

### 워크스페이스 (`project`)
- `project.list {}` → `{items:[Project]}`; `project.create {name, path, create_dir}` → Project; `project.update {id, name?, approval_policy?, default_profile_id?, default_thinking?, instructions?, write_paths?, user_services?}` → Project; `project.delete {id}` → `{}` (파일은 지우지 않음)
- Project = `{id, name, path, approval_policy:"ask"|"auto_edit"|"full", default_profile_id|null, default_thinking|null, instructions, write_paths:[string], user_services:bool, git:{branch, dirty}|null, created_at}`. 서버의 기본 정책은 `ask` 이고, 앱과 대화형 터미널 클라이언트는 새 워크스페이스를 `full` 로 만든다(화면에서 바꿀 수 있음). `write_paths` 는 명령이 워크스페이스 밖에서 쓸 수 있는 폴더(16개까지). `user_services` 는 명령에 유닉스 소켓(`systemctl --user` 등)과 `~/.config/systemd/user` 쓰기를 허용한다. 기본 false.
- Tether 의 상태 폴더, `~/.ssh`, `~/.config/systemd` 등을 포함하거나 그 안에 있는 폴더는 워크스페이스와 `write_paths` 로 쓸 수 없다(`invalid_params`). 이미 등록된 것은 작업이 실패한다.
- `fs.list {path}` → `{path, parent|null, entries:[{name, path, kind:"dir"|"file"|"link", size, modified_at}], truncated}`. path 생략 시 홈.
- `file.preview {path, max_edge}` → `{preview_path, width, height, original_width, original_height, original_size}`. 서버가 축소 JPEG 을 캐시에 만들고 앱은 SFTP 로 받는다. 원본 픽셀 수 제한 필수.

### 세션 (`thread`)
- `thread.list {project_id|null, archived, limit, cursor|null}` → `{items:[Thread], next_cursor|null}`
- `thread.create {project_id, title|null}` → Thread; `thread.update {id, title?, archived?}` → Thread; `thread.delete {id}` → `{}`
- Thread = `{id, project_id, title, state:"idle"|"running"|"waiting_approval", last_seq, updated_at, profile_id|null, thinking|null, archived, parent_id|null}`. `parent_id` 가 있으면 서브에이전트의 세션이다. 목록에는 나오지 않고, 구독과 승인만 되며 `turn.start` 는 `invalid_params` 다.
- `turn.start {thread_id, client_id, text, profile_id, thinking, queue?}` → `{turn_id|null, queued}`. 같은 (thread_id, client_id) 재전송은 기존 결과를 반환하고 다시 실행하지 않는다. 실행 중이면 `queue` 가 true 일 때 대기열에 넣고(`turn_id` 는 null), 아니면 `busy`. 앱은 항상 `queue: true` 로 보낸다.
- 한도: 진행 중인 세션 64개, 세션별 대기열 50개, 접속 64개(hello 에서 `busy`), 접속마다 동시 요청 64개(넘으면 읽기를 늦춘다). 모델 호출은 실행 중인 슬롯 수만큼만 보내고 온 순서대로 기다린다. 429·503 은 3분까지 다시 시도한다.
- 작업이 `completed` 로 끝나면 대기열의 다음 글을 바로 시작한다. 중단, 실패, 데몬 재시작 뒤에는 저절로 시작하지 않고 남겨 둔다. 연결이 끊겨도 서버가 이어서 처리한다.
- `queue.steer {thread_id, client_id}` → `{}`. 대기 중인 글을 진행 중인 작업의 다음 모델 호출 앞에 끼워 넣는다. 그 전에 작업이 끝나면 대기열의 맨 앞이 된다. 쉬고 있으면 바로 새 작업으로 시작한다. 이미 처리됐으면 `conflict`.
- `queue.remove {thread_id, client_id}` → `{}`. 이미 처리됐으면 `conflict`.
- `turn.interrupt {thread_id}` → `{}`
- `approval.respond {approval_id, decision:"approve"|"approve_for_turn"|"deny"}` → `{}`. 이미 처리됐으면 `conflict`.
- `events.subscribe {thread_id, after_seq}` → `{last_seq}`. after_seq 다음 저장 이벤트부터 순서대로 보내고 이어서 실시간으로 보낸다. 경계에서 누락·중복이 없어야 한다. `events.unsubscribe {thread_id}` → `{}`.
- `threads.watch {}` → `{}`: 이후 목록 변화를 `thread.changed` 알림 `{thread:Thread}` 으로 받는다.

## 5. 이벤트
알림 method `event`, params `{thread_id, seq, at, turn_id|null, type, data}`. seq 는 세션별 1부터 빈틈없이 증가하며 저장 후 전송한다.
- `turn.started {text, profile_id, thinking, client_id}` (0.1 의 기록은 `catalog_id`, `effort`)
- `queue.added {client_id, text, profile_id, thinking}`, `queue.steered {client_id}`, `queue.removed {client_id}`: `turn_id` 는 null. 같은 `client_id` 의 `turn.started` 나 `turn.steered` 가 오면 대기열에서 빠진 것이다.
- `turn.steered {client_id, text}`: 진행 중인 작업에 끼워 넣은 지시
- `turn.waiting {reason:"slot"|"memory"|"busy"|null}`: 모델 차례, 메모리, 바쁜 엔진을 기다린다. null 이면 풀렸다.
- `message.delta {item_id, text}` (서버가 50~100ms 로 묶음), `message.completed {item_id, text}` (전체 본문이 최종)
- `reasoning.delta {item_id, text}`, `reasoning.completed {item_id, text}`
- `tool.started {item_id, name, arguments, summary}`, `tool.output {item_id, text}`, `tool.completed {item_id, ok, exit_code|null, output, truncated, diff|null, files:[{path, kind:"image"|"video"}]}`
- `subagent.started {item_id, thread_id, profile_id, profile, thinking}`: 도구 `item_id` 가 시작한 세션
- `approval.requested {approval_id, item_id, name, summary, arguments, subagent|null}` (서브에이전트의 요청은 부모 세션에도 나타나며 어느 쪽에서 답해도 된다), `approval.resolved {approval_id, decision}`
- `context.compacted {before_tokens, after_tokens}`
- `turn.completed {status:"completed"|"interrupted"|"failed", error|null, usage:{input_tokens, output_tokens}|null}`
데몬이 재시작되면 실행 중이던 턴은 `failed`(error "데몬 재시작")로 마감한다. 도구를 자동으로 다시 실행하지 않는다.

## 6. Config 문서
```json
{
  "schema": 2,
  "default_profile_id": "qwen",
  "models": [
    {"id":"qwen","name":"Qwen3.5-4B Q4_K_M","engine":"llama_cpp","model":"qwen",
     "settings":{"model_path":"/home/me/.local/share/tether/models/qwen/m.gguf"},
     "tools":true,"vision":true,"max_context":262144,
     "thinking":[{"id":"off","label":"생각 안 함","params":{}},{"id":"on","label":"생각","params":{}}]}
  ],
  "profiles": [
    {"id":"qwen","model_id":"qwen","name":"Qwen3.5-4B Q4_K_M","order":0,"hidden":false,
     "settings":{"device":"auto","slots":1,"context_per_slot":65536},
     "thinking":["off","on"],"default_thinking":"on",
     "max_output_tokens":16384,"compact_at":45056,
     "sampling":{"temperature":null,"top_p":null},"instructions":""}
  ]
}
```
새로 설치하면 `models` 와 `profiles` 가 비어 있고 `default_profile_id` 는 null 이다.
- `models` 는 설치가 채운다. `settings` 는 모델에 고정된 값이며 프로파일의 같은 값보다 우선한다.
- `profiles[].name` 은 별명이다. 대소문자를 무시하고 겹칠 수 없다. 서브에이전트도 이 이름으로 고른다.
- `thinking` 은 모델의 목록 중 허용할 것이다.
- 이미지·영상 모델(`media` 백엔드)의 프로파일은 `id, model_id, name, settings` 만 쓰고 기본 프로파일이 될 수 없다.
- 대화 프로파일의 `media` 는 이미지·영상 작업마다 쓸 프로파일이다: `{작업: profile_id | "off"}`. 없는 작업은 자동이며, 할 수 있는 모델을 프로파일 순서대로 모두 쓸 수 있고 첫 번째가 기본이다. 작업은 `image`(생성), `edit`(수정), `upscale`, `video`(생성), `v2v`(영상 수정), `talk`(음성 영상), `video_upscale`. 프로파일을 지우면 그것을 가리키던 선택도 지운다.
- schema 1(0.1.x 의 `backends`, `catalog`)은 읽을 때 옮긴다. 다음에 적용할 때 schema 2 로 저장하므로 그 전에는 0.1.4 로 되돌려도 그대로 쓸 수 있다.

자동 시험은 환경 변수 `TETHER_TEST_ADAPTERS` 가 있을 때만 `mock`, `openai`, `command` 를 쓴다. 제품에서는 나타나지 않는다.
모델 엔진이 127.0.0.1 에 여는 포트는 엔진 내부용이며 앱 연결에 쓰지 않는다.

검사 규칙(최소): ID 형식·중복·참조, 별명 중복, 모델 파일 존재, `context_per_slot` ≤ 모델의 `max_context`, `max_output_tokens` 와 `compact_at` < 컨텍스트, thinking 참조, 없는 비밀값, 예상 메모리 초과(warning).

Adapter = `{id, name, managed, media, description, fields:[Field], tasks:[{id, label, models:[모델 id]}]}`. `tasks` 는 이미지·영상 백엔드에만 있다.
Field = `{key, label, help, type:"string"|"int"|"float"|"bool"|"enum"|"path"|"fixed"|"secret"|"string_list"|"string_map"|"loras", required, default, options:[{value,label}]|null, min|null, max|null, apply:"immediate"|"restart", group, models:[모델 id]}`. `models` 가 비어 있지 않으면 그 모델의 프로파일에만 보인다. `loras` 의 값은 `[{id, strength}]` 이며 강도는 -2 ~ 2 다.
`fixed` 는 설치가 정하는 값이라 앱은 보여 주기만 한다. 앱은 이 정보로 프로파일 설정 화면을 만든다. 앱에 백엔드별 화면을 고정하지 않는다.

시험용 mock scenario: `echo`, `markdown`, `tool_read`, `tool_shell`, `tool_edit`, `long`(긴 출력), `error`, `disconnect`(스트림 중단).

## 7. 도구와 권한
도구: `read_file`, `list_files`, `search`, `write_file`, `edit_file`, `shell`. 쓸 모델이 있는 작업마다 `generate_image`, `edit_image`, `upscale_image`, `generate_video`, `edit_video`, `talking_video`, `upscale_video`(뒤의 셋은 ffmpeg 도 있어야 한다), 모델이 그림을 볼 수 있으면 `view_image`(영상이면 한 장면). 윤곽선만 보는 모델로 `edit_video` 를 부르면, 그 작업에서 아직 보지 않은 영상일 때 실행하지 않고 한 장면을 먼저 보여 준다. 부모 세션에는 `subagent {task, profile?, thinking?}`: 프로파일을 생략하면 세션과 같은 것을 쓴다. 서브에이전트는 다시 서브에이전트를 부를 수 없다.
파일 도구는 심볼릭 링크를 풀어서 워크스페이스 밖이면 거부. `shell` 과 그 자식은 Landlock 으로 워크스페이스, 세션 임시 폴더, 도구 캐시, `/dev/shm`, `write_paths` 에만 쓴다. 유닉스 소켓은 seccomp 로 막는다(`user_services` 이면 막지 않으며, 이때 밖에 쓰는 것을 막는다고 보장하지 못한다). 읽기와 인터넷은 허용한다. Landlock ABI 3(커널 6.2) 미만이면 실행을 거부하고 `system.status.warnings` 에 알린다.
`ask`: 쓰기·편집·이미지·영상·shell 승인. `auto_edit`: shell 만 승인. `full`: 승인 없음. 중단하면 자식 프로세스 그룹까지 종료.

## 8. 설치
`installer/bootstrap.sh` (POSIX sh, 서버 담당 작성, 앱 자산에 복사). 앱이 `sh -s -- <명령>` 의 stdin 으로 보낸다. stdout 은 NDJSON.
- `probe` → `{"type":"probe","os","arch","target":"x86_64-unknown-linux-musl"|"aarch64-unknown-linux-musl"|null,"home","downloader":"curl"|"wget"|null,"sha256":bool,"systemd_user":bool,"linger":bool,"free_bytes","installed_version":string|null,"os_name","cpu","threads","memory_bytes","gpus":[{"name","total","shared_total"}],"npu":string|null}`. 설치 전에 앱이 사양을 보여 주는 데 쓴다.
- `fetch-text --url URL` → `{"type":"text","base64"}` (휴대폰이 못 받을 때 manifest 용, 1 MiB 제한)
- `install --version V --sha256 H --size N (--url URL | --file PATH)` → `{"type":"step","name":"download"|"verify"|"unpack"|"activate"|"start"|"health","state":"start"|"ok"|"error","message"}` ..., 마지막 `{"type":"result","ok",...}`
- 단계는 멱등이고 재실행하면 이어진다. 활성 턴이 있으면 전환하지 않고 `busy`. health 실패 시 이전 버전으로 되돌린다.

릴리스: `<base>/v<ver>/manifest.json`, `manifest.json.sig`(manifest 바이트의 Ed25519 서명, base64), `tether-<target>`.
manifest = `{"schema":1,"version","protocol":1,"artifacts":[{"target","file","sha256","size"}]}`
앱이 내장 공개키로 서명을 확인한 뒤 sha256 을 스크립트에 넘긴다. 저장소 주소는 앱의 빌드 설정값(`tether.releaseBaseUrl`)이며 기본은 `https://github.com/kyj9447/tether/releases/download` 이다. 비어 있으면 SFTP 설치만 사용한다. SFTP 경로도 서명된 manifest 를 확인한다.
정식 릴리스의 공개키는 `installer/release-signing.pub`, 개인키는 저장소 밖에만 둔다. 개발용 서명 개인키는 저장소 밖 `~/.config/tether-dev/` (0600). 공개키는 `installer/dev-signing.pub` (원시 32바이트 base64).

## 9. 구현 중 확정한 추가 항목
호환되는 추가이며, 앱은 없는 경우도 처리한다.
- `system.shutdown {force}`; `approval.requested.diff`; `approval.resolved.reason`; `fs.list` 링크의 `target_kind`; 삭제된 세션의 `thread.changed` 에 `deleted:true`.
- 설치 결과의 `code`, `message`, `version`, `rolled_back`. code: `busy`, `hash_mismatch`, `size_mismatch`, `health_failed`, `download_failed`, `locked`, `no_space`, `version_mismatch`, `stop_failed`, `file_missing`, `no_downloader`, `invalid_args`, `too_large`, `no_sha256`, `internal`.
- systemd 사용자 서비스는 linger 가 켜져 있을 때만 쓴다. 아니면 백그라운드로 실행한다.
- `approve_for_turn` 은 그 턴의 같은 이름 도구에만 적용한다.
- `gpu_layers:-1` 은 엔진 기본값.
- `config.rollback.base_revision` 은 선택. `project.update` 의 null 은 해제, 생략은 유지.
- 출력 한도 도달과 빈 응답은 `failed`. 꺼진 관리형 백엔드는 `auto_start` 가 없으면 `backend_unavailable`.
- 워크스페이스의 `AGENTS.md` 를 지침에 자동으로 포함한다.
