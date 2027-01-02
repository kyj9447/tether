# Tether 서버

로컬 모델 코딩 에이전트의 서버 쪽이다. 밖에서는 SSH 로, 같은 계정의 터미널에서는 바로 접속한다. 실행 파일 하나(`tether`)에 데몬, bridge, 터미널 클라이언트가 들어 있다. 계약은 [`docs/SPEC.md`](../docs/SPEC.md)를 따른다.

## 빌드

호스트에 Rust 나 C 컴파일러가 없어도 된다. podman 컨테이너에서 빌드하고 캐시는 `~/.cache/tether-dev/server` 에 둔다.

```sh
dev/cargo.sh build                 # 개발 빌드
../installer/release.sh            # 정적 musl x86_64·aarch64 + manifest + 서명 → installer/dist/v<버전>/
../installer/verify.sh DIR         # 서명과 해시 확인
```

서명 키는 `~/.config/tether-dev/dev-signing.pem`(개발용)이고, 다른 키는 `TETHER_SIGNING_KEY` 로 지정한다. 공개키는 `installer/dev-signing.pub` 이다. 정식 배포는 저장소 밖에 둔 배포 키로 만든다.

```sh
TETHER_SIGNING_KEY=배포키.pem TETHER_SIGNING_PUB=$PWD/../installer/release-signing.pub ../installer/release.sh
```

## 시험

```sh
dev/cargo.sh test                  # 단위·통합
testing/all.sh                     # 위 + clippy + 설치 스크립트 + 실제 SSH E2E (일반·systemd·linger 없음)
```

SSH 시험 서버만 따로 쓰려면 다음과 같이 한다. 공개키 인증만 받고 127.0.0.1 에만 연다.

```sh
testing/sshd.sh start --name app [--port 2222] [--systemd [--linger]] [--product]   # host, port, user, key, fingerprint 를 JSON 으로 출력
testing/sshd.sh stop --name app
```

`--product` 가 없으면 시험용 가짜 모델이 켜진다.

## 터미널에서 쓰기

대화형 클라이언트는 `tether` 로 연다. 사용법은 [저장소 README](../README.md#터미널에서-쓰기)에 있다. 아래는 스크립트에서 한 번씩 부르는 명령이다.

`TETHER_HOME=/어떤/폴더` 를 주면 설치·상태가 그 아래로 격리되고 systemd 를 쓰지 않는다.

```sh
tether cli hello
tether cli projects create 이름 /경로 [--mkdir]
tether cli chat --project /경로 "할 일"          # 승인은 y / a / n. --yes 는 모두 허용
tether cli attach 세션ID                           # Ctrl+C 로 나가도 작업은 계속된다
tether cli config get > c.json                   # 고친 뒤
tether cli config apply c.json [--now] [--force]
tether cli rpc model.search '{"engine":"llama_cpp","query":"qwen3.5"}'
tether cli rpc model.install '{"engine":"llama_cpp","source":"huggingface","id":"저장소","variant":"크기"}'
tether cli rpc job.list                          # 진행 상황
tether cli profiles test 프로파일ID inference
printf %s "$TOKEN" | tether cli secret set hf_token   # 동의가 필요한 모델만
tether cli rpc METHOD '{"json":"params"}'
tether cli --via "ssh HOST .local/share/tether/current/tether bridge" status
```

종료 코드: 0 성공, 1 오류, 3 데몬이 꺼져 있음(`--no-start`), 4 작업 중(`busy`).

## 구조

| 파일 | 내용 |
|---|---|
| `daemon.rs` | 시작 잠금, 소켓, bridge |
| `rpc.rs` | 연결별 JSON-RPC, 이벤트 구독 |
| `sandbox.rs` | 명령의 쓰기 제한 |
| `gate.rs` | 모델별 슬롯 대기 줄 |
| `app.rs` | 설정 적용, 턴·승인 상태, 재시작 복구 |
| `agent.rs` | 모델 호출과 도구 반복, 컨텍스트 압축 |
| `model.rs` `http_model.rs` `mock.rs` | Responses / Chat Completions / 시험용 가짜 모델 |
| `engine.rs` `../engines/*.sh` | 엔진 목록, 설치·삭제 스크립트, 실행 인자 |
| `hub.rs` `models.rs` `blobs.rs` `jobs.rs` | 배포처 검색과 내려받기, 모델 등록·삭제, 같은 파일 재사용, 설치 작업 큐 |
| `media.rs` `lora.rs` | 이미지·영상 생성과 시험 실행, 모델 계열, LoRA |
| `monitor.rs` `sys.rs` | 메모리·CPU·GPU·NPU 사용량, 호스트 사양 |
| `backend.rs` `proc.rs` | 관리형 엔진, 프로세스 트리 종료 |
| `config.rs` `adapters.rs` `gguf.rs` | 설정 검사·차이·메모리 추정, 어댑터 설명 |
| `tools.rs` `files.rs` `store.rs` `secrets.rs` | 도구, 파일·미리보기, SQLite, 비밀값 |

구독은 항상 SQLite 에서 순서대로 읽고 알림은 깨우는 데만 쓴다. 그래서 재접속과 느린 클라이언트에서도 누락이나 중복이 생기지 않는다.

## 알려진 한계

- `shell` 은 `sandbox.rs` 가 쓰기를 워크스페이스 안으로 제한한다(Landlock, seccomp). 읽기는 막지 않으므로 명령은 `secrets.json` 도 읽을 수 있다. 출력에 비밀값이 그대로 있으면 가리지만, 인코딩된 값은 가리지 못한다.
- 스스로 세션을 분리하고 부모까지 끊은 프로세스(이중 fork 데몬)는 중단해도 남을 수 있다. 정상 종료한 명령이 백그라운드로 남긴 프로세스도 끝내지 않는다.
- 토큰 수는 바이트로 추정하고, 백엔드가 사용량을 주면 그 비율로 보정한다.
- 메모리 추정은 GGUF 기준 상한이다. 연산 버퍼는 빠지고 슬라이딩 창은 반영하지 않는다.
- NPU 가 쓰는 메모리는 커널이 알려 주지 않아 추정치다.
- 이벤트와 압축 전 대화 기록은 세션을 지울 때까지 보관한다.
