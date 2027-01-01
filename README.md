# Tether

로컬 LLM으로 코딩 에이전트를 돌리는 리눅스 서버 데몬과, 그것을 조작하는 안드로이드 앱입니다.

- 앱과 서버는 **SSH로만** 연결합니다. 공개키 인증만 지원하며 데몬은 네트워크 포트를 열지 않습니다.
- 대화와 도구 실행은 서버가 맡습니다. 앱을 끄거나 연결이 끊겨도 작업은 계속되고, 다시 접속하면 이어집니다.
- 접속에 성공하면 앱이 이 저장소의 [릴리스](https://github.com/kyj9447/tether/releases)에서 서버를 받아 서명과 해시를 확인하고 설치합니다. 로그아웃해도 작업이 이어지게 하는 설정에 관리자 권한이 필요하면 앱이 sudo 암호를 한 번 묻고, 건너뛸 수도 있습니다.
- 서버의 사양을 조사해 쓸 수 있는 백엔드와 모델만 보여 줍니다. 고르면 서버가 설치와 내려받기를 합니다.
- 세션은 프로파일(모델, 연산 장치, 컨텍스트, 압축 시점, thinking)을 골라 대화하고, 이미지·영상 도구와 서브에이전트를 부를 수 있습니다.
- 서버의 메모리(모델, KV 캐시), CPU, GPU, NPU 사용량을 앱에서 봅니다.

지원: 서버는 Linux x86_64(ARM64 빌드는 실행 시험 전), 앱은 Android 9 이상(Android 12에서 시험).

## 앱 설치
1. 휴대폰에서 [최신 릴리스](https://github.com/kyj9447/tether/releases/latest)의 `tether-버전.apk`를 받아 엽니다. 브라우저의 "출처를 알 수 없는 앱 설치"를 허용해야 합니다.
2. 앱에서 서버 주소와 계정을 넣고 SSH 키를 만들거나 가져옵니다.
3. 공개키를 서버에 등록하고 접속합니다. 서버 프로그램은 자동으로 설치됩니다.

APK 서명 인증서 SHA-256: `68c7604d38b32f4565024b65ce40dafe53e3972129e730b8ffe8a06d37c174a4`

## 설정 구조
```
SSH 연결 ─┬─ 백엔드 ── 모델 ── 프로파일 (별명)
          └─ 워크스페이스 ── 세션 (프로파일 + thinking)
```
모든 설정은 SSH 연결 아래에 있고, 단계마다 여러 개를 둘 수 있습니다.

## 백엔드
앱의 **설정 → 백엔드 추가**에서 고릅니다. 사용자 폴더(halogen은 podman 이미지)에 설치합니다. GPU·NPU 권한이나 시스템 패키지가 필요하면 앱이 실행할 명령을 보여 주고 sudo 암호를 받습니다. 암호는 서버의 sudo에만 전달하고 저장하지 않습니다.

| 백엔드 | 쓸 수 있는 서버 | 받는 곳 | 라이선스 |
|---|---|---|---|
| [llama.cpp](https://github.com/ggml-org/llama.cpp) | 대부분의 PC (Vulkan, CUDA, CPU) | GitHub 릴리스 | MIT |
| [halogen](https://github.com/peonist-ai/halogen-flash-server) | AMD Strix Halo | 공식 컨테이너 이미지 | 전용 EULA (비공개 소스) |
| [SnowLLM](https://github.com/SnowLLM/SnowLLM) | AMD Ryzen 내장 GPU (RDNA 3, 3.5) | PyPI, AMD ROCm | Apache-2.0 |
| [FastFlowLM](https://fastflowlm.com) | AMD XDNA2 NPU (실제 NPU 실행은 시험 전) | GitHub 릴리스 | MIT (NPU 커널은 비공개) |
| [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) | 이미지·영상 생성 (Vulkan, CPU) | GitHub 릴리스 | MIT |

모델은 Hugging Face와 ModelScope에서 찾습니다. 서버에 똑같은 파일이 있으면 다시 받지 않습니다.

0.1.4의 모델과 설정은 프로파일로 옮겨집니다. 0.1.3 이하의 외부 게이트웨이와 가짜 모델 설정은 지워집니다. 대화 기록은 남습니다.

## 버전
- 서버는 6시간마다 이 저장소의 최신 릴리스를 확인하고, 서명이 맞으면 작업과 접속이 없을 때 스스로 업데이트합니다. 문제가 생기면 이전 버전으로 돌아갑니다. 끄려면 서버에서 `touch ~/.local/state/tether/no-auto-update` 를 실행합니다.
- 앱이 서버보다 낮으면 연결을 거부하고 업데이트 링크를 보여 줍니다. 서버의 작업은 계속됩니다.
- 앱이 더 높으면 그대로 연결하고, 서버에 업데이트를 요청합니다. 버전을 낮추는 일은 없습니다.
- 작업 중에 접속하면 진행 중인 세션이 바로 열리고, 지금까지의 출력과 승인 요청이 이어집니다.
- 0.1.2 이하 서버에는 정기 업데이트가 없습니다. 앱에서 **서버 업데이트**를 한 번 눌러야 합니다.

## 주의
에이전트의 `shell` 도구는 격리되지 않으며 **접속한 계정의 모든 권한**으로 실행됩니다. 기본값은 파일 수정과 명령을 매번 승인받는 방식입니다.

## 구성
| 폴더 | 내용 |
|---|---|
| [`server/`](server/README.md) | Rust 데몬과 CLI |
| [`android/`](android/README.md) | Kotlin 앱 |
| `installer/` | 설치 스크립트, 릴리스 생성·검증 |
| [`docs/SPEC.md`](docs/SPEC.md) | 앱과 서버의 공통 규격 |

## 릴리스 확인
```sh
installer/verify.sh 받은_폴더 installer/release-signing.pub
```
