# Tether

로컬 LLM으로 코딩 에이전트를 돌리는 리눅스 서버 데몬과, 그것을 조작하는 안드로이드 앱입니다.

- 앱과 서버는 **SSH로만** 연결합니다. 서버에 로그인한 터미널에서는 `tether` 명령으로 같은 세션을 바로 쓸 수 있습니다. 공개키 인증만 지원하며 데몬은 네트워크 포트를 열지 않습니다.
- 대화와 도구 실행은 서버가 맡습니다. 앱을 끄거나 연결이 끊겨도 작업은 계속되고, 다시 접속하면 이어집니다.
- 접속에 성공하면 앱이 이 저장소의 [릴리스](https://github.com/kyj9447/tether/releases)에서 서버를 받아 서명과 해시를 확인하고 설치합니다. 모두 계정의 홈 폴더에 설치하며, 앱과 서버는 관리자 권한을 쓰거나 암호를 묻지 않습니다.
- 서버의 사양을 조사해 쓸 수 있는 백엔드와 모델만 보여 줍니다. 고르면 서버가 설치와 내려받기를 합니다.
- 세션은 프로파일(모델, 연산 장치, 컨텍스트, 압축 시점, thinking)을 골라 대화하고, 이미지·영상 도구와 서브에이전트를 부를 수 있습니다. 이미지·영상 작업마다 쓸 모델도 프로파일에서 고릅니다.
- 작업 중에 보낸 글은 서버의 대기열에 들어가 차례로 실행됩니다. **Steer**를 누르면 진행 중인 작업에 바로 끼워 넣습니다.
- 서버의 메모리(모델, KV 캐시), CPU, GPU, NPU 사용량을 앱에서 봅니다.

지원: 서버는 Linux x86_64(ARM64 빌드는 실행 시험 전), 앱은 Android 9 이상(Android 12에서 시험).

## 앱 설치
1. 휴대폰에서 [최신 릴리스](https://github.com/kyj9447/tether/releases/latest)의 `tether-버전.apk`를 받아 엽니다. 브라우저의 "출처를 알 수 없는 앱 설치"를 허용해야 합니다.
2. 앱의 **키 관리**에서 SSH 키를 만들거나 가져와 공개키를 서버에 등록합니다([서버 사전 준비](#서버-사전-준비)).
3. **SSH 연결 추가**에서 서버 주소와 계정을 넣고 키를 골라 접속합니다. 서버 프로그램은 자동으로 설치됩니다.

APK 서명 인증서 SHA-256: `68c7604d38b32f4565024b65ce40dafe53e3972129e730b8ffe8a06d37c174a4`

## 서버 사전 준비
앱이 대신 하지 않는 일입니다. 서버 관리자가 터미널에서 한 번만 해 두면 됩니다. 아래의 `계정`은 앱이 접속할 리눅스 계정으로 바꾸세요.

### 1. 공개키 등록 (필수)
비밀번호 접속은 지원하지 않습니다. 앱의 **키 관리 → 키 → 서버에 등록**에서 명령을 복사해 **접속할 계정으로** 실행하세요. 직접 하려면:
```sh
mkdir -p ~/.ssh && chmod 700 ~/.ssh
echo 'ssh-ed25519 AAAA... 앱에서 복사한 공개키' >> ~/.ssh/authorized_keys
chmod 600 ~/.ssh/authorized_keys
```
처음 접속할 때 앱에 나오는 지문은 서버에서 `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub`로 확인합니다.

### Cloudflare Tunnel로 접속할 때만
서버의 SSH 포트를 열지 않고 [Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/use-cases/ssh/)로 접속할 수 있습니다.
1. 서버에서 `cloudflared`를 실행하고, 터널에 공개 호스트 이름(예: `ssh.example.com`)을 추가해 서비스를 `ssh://localhost:22`로 지정합니다.
2. 앱의 SSH 연결에서 **Cloudflare Tunnel 로 접속**을 켜고 그 호스트 이름을 적습니다. 휴대폰에는 다른 앱이 필요 없습니다.

공개키 인증과 호스트 지문 확인은 직접 접속할 때와 같습니다. Cloudflare Access 로그인이 걸린 호스트 이름은 지원하지 않습니다. Access 없이 쓰면 호스트 이름을 아는 누구나 SSH 로그인 화면까지 닿으므로, 서버의 sshd에서 비밀번호 로그인을 끄세요(`PasswordAuthentication no`).

### 2. 로그아웃해도 작업 유지 (권장)
```sh
sudo loginctl enable-linger 계정
```
없어도 백그라운드 프로세스로 실행됩니다. 다만 재부팅한 뒤에는 앱이 접속할 때 다시 시작하고, 로그아웃할 때 프로세스를 모두 끝내도록 설정된 서버에서는 작업이 멈춥니다. 이미 Tether를 설치했다면 앱의 **설정 → 서버 정보**에서 서버 프로그램을 다시 설치해야 적용됩니다.

### 3. GPU 권한
AMD·Intel GPU를 쓰려면 계정이 장치를 열 수 있어야 합니다.
```sh
sudo usermod -aG render,video 계정
```
NVIDIA는 이 권한 대신 드라이버가 필요합니다. `nvidia-smi`가 접속할 계정에서 실행되면 됩니다.

### 4. NPU 권한 (FastFlowLM을 쓸 때만)
```sh
sudo usermod -aG render 계정
echo '계정 - memlock unlimited' | sudo tee /etc/security/limits.d/90-tether.conf
```
**Strix Halo에서는 GPU와 NPU를 동시에 쓰면 컴퓨터가 멈출 수 있습니다.**

### 5. 시스템 패키지 (쓰는 백엔드만, Ubuntu·Debian 기준)
| 백엔드 | 패키지 |
|---|---|
| llama.cpp | `libgomp1`, GPU를 Vulkan으로 쓰면 `libvulkan1 mesa-vulkan-drivers` |
| halogen | `podman` |
| SnowLLM | `python3-venv` |
| Strata | `curl` |
| stable-diffusion.cpp | `unzip`, GPU를 Vulkan으로 쓰면 `libvulkan1 mesa-vulkan-drivers` |

```sh
sudo apt install 패키지
```

### 적용
그룹과 memlock은 **그 계정의 프로세스를 모두 끝내고 다시 로그인해야** 적용됩니다. 가장 확실한 방법은 재부팅입니다. 확인은 그 계정으로 접속해 `id`와 `ulimit -Hl`을 실행합니다.

## 터미널에서 쓰기

서버에 로그인한 터미널에서도 앱과 같은 세션을 쓸 수 있습니다. 앱에서 시작한 작업을 이어 보거나, 그 반대도 됩니다.

```sh
tether              # 연결 → 워크스페이스 → 세션
tether open 이름    # 연결을 골라 바로 열기
tether connections add 이름 --workspace ~/project --profile 별명
```

- `tether`를 찾지 못하면 다시 로그인하거나 `~/.local/share/tether/current/tether`로 실행합니다.
- **로컬 연결**은 로그인한 계정의 Tether에 접속합니다. 다른 계정의 Tether에는 접속할 수 없습니다.
- 연결마다 바로 열 워크스페이스, 새 세션의 프로파일과 thinking을 정해 둘 수 있습니다.
- 작업 중에 보낸 글은 대기열에 들어갑니다. `/steer`로 끼워 넣고 `/stop`으로 중단합니다. 전체 명령은 `/help`에 있습니다.
- Ctrl+D로 나가도 작업은 서버에서 계속됩니다.
- 백엔드, 모델, 프로파일 설정은 워크스페이스 목록의 `s`에 있습니다.

## 설정 구조
```
SSH 연결 ─┬─ 백엔드 ── 모델 ── 프로파일 (별명)
          └─ 워크스페이스 ── 세션 (프로파일 + thinking)
```
모든 설정은 SSH 연결 아래에 있고, 단계마다 여러 개를 둘 수 있습니다.

## 백엔드
앱의 **설정 → 백엔드 추가**에서 고릅니다. 사용자 폴더(halogen은 podman 이미지)에 설치합니다. GPU·NPU 권한이나 시스템 패키지가 빠져 있으면 앱이 이유를 알려 줍니다. [서버 사전 준비](#서버-사전-준비)를 마친 뒤 새로 고치세요.

| 백엔드 | 쓸 수 있는 서버 | 받는 곳 | 라이선스 |
|---|---|---|---|
| [llama.cpp](https://github.com/ggml-org/llama.cpp) | 대부분의 PC (Vulkan, CUDA, CPU) | GitHub 릴리스 | MIT |
| [halogen](https://github.com/peonist-ai/halogen-flash-server) | AMD Strix Halo | 공식 컨테이너 이미지 | 전용 EULA (비공개 소스) |
| [SnowLLM](https://github.com/SnowLLM/SnowLLM) | AMD Ryzen 내장 GPU (RDNA 3, 3.5) | PyPI, AMD ROCm | Apache-2.0 |
| [Strata](https://github.com/Niko1221/Strata) | NVIDIA RTX 20 이상(드라이버 575 이상) 또는 AMD RX 6000 이상·Strix Halo. 메모리보다 큰 모델도 디스크에서 읽어 실행 | GitHub 릴리스 | MIT |
| [FastFlowLM](https://fastflowlm.com) | AMD XDNA2 NPU (실제 NPU 실행은 시험 전) | GitHub 릴리스 | MIT (NPU 커널은 비공개) |
| [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) | 이미지·영상 생성 (Vulkan, CUDA, CPU) | GitHub 릴리스 | MIT |

모델은 Hugging Face와 ModelScope에서 찾습니다. 서버에 똑같은 파일이 있으면 다시 받지 않습니다.

### 이미지·영상 모델
stable-diffusion.cpp 백엔드에서 설치합니다. 대화 프로파일의 **이미지·영상 모델**에서 작업마다 쓸 모델을 고르거나 끄고, 크기·길이·배율 같은 기본값은 그 모델의 프로파일에서 정합니다.

아래는 바로 쓸 수 있는 추천 모델입니다.

| 모델 | 하는 일 | 라이선스 |
|---|---|---|
| FLUX.2 klein 4B | 이미지 생성, 수정 | Apache-2.0 |
| Z-Image-Turbo | 이미지 생성 | Apache-2.0 |
| SeedVR2 | 이미지·영상 업스케일 | Apache-2.0 |
| Real-ESRGAN | 이미지 업스케일 | BSD-3-Clause |
| MiniMax-H3 Flash | 영상 생성 (소리와 말 포함, 첫·마지막 장면 지정) | MiniMax-H3 커뮤니티 |
| MiniMax-H3 Flash Ref | 영상 일부 바꾸기 (옷, 물건, 배경. 참고 이미지) | MiniMax-H3 커뮤니티 |
| Wan2.2 TI2V 5B | 영상 생성 (소리 없음) | Apache-2.0 |
| Wan2.1 VACE 1.3B | 영상 화풍 바꾸기 (윤곽선을 따라 다시 그림) | Apache-2.0 |
| Wan2.2 S2V 14B | 음성 영상 (사진과 음성으로 말하는 영상) | Apache-2.0 |

다른 모델은 Hugging Face에서 찾아 직접 구성합니다.

1. 모델을 고르고 **계열**을 확인합니다. SDXL, SD 1.5, FLUX.1, FLUX.2 klein, Z-Image, Qwen-Image, Wan, MiniMax-H3 계열을 지원합니다.
2. 텍스트 인코더와 VAE는 계열의 기본값이 채워지며, 다른 파일로 바꿀 수 있습니다.
3. 모델의 프로파일에서 LoRA를 더하고 강도를 정합니다. 배포 페이지에 적힌 호출어는 자동으로 붙고, 없으면 **지시 앞에 붙일 말**에 적습니다.
4. **시험 실행**으로 결과가 나오는지 확인합니다. 직접 구성한 조합은 동작이 보장되지 않습니다.

한 파일로 된 `.safetensors`와 `.gguf`만 쓸 수 있습니다. diffusers 폴더 형식과, 본체가 둘인 Wan2.2 A14B는 지원하지 않습니다.

영상 모델을 받으면 [imageio-ffmpeg](https://pypi.org/project/imageio-ffmpeg/)의 ffmpeg(GPL)도 함께 받습니다. 세션의 명령에서도 쓸 수 있어, 자르기·잇기·소리 넣기는 모델 없이 됩니다.

0.1.4의 모델과 설정은 프로파일로 옮겨집니다. 0.1.3 이하의 외부 게이트웨이와 가짜 모델 설정은 지워집니다. 대화 기록은 남습니다.

## 버전
- 서버는 6시간마다 이 저장소의 최신 릴리스를 확인하고, 서명이 맞으면 작업과 접속이 없을 때 스스로 업데이트합니다. 문제가 생기면 이전 버전으로 돌아갑니다. 끄려면 서버에서 `touch ~/.local/state/tether/no-auto-update` 를 실행합니다.
- 앱이 서버보다 낮으면 연결을 거부하고 업데이트 링크를 보여 줍니다. 서버의 작업은 계속됩니다.
- 앱이 더 높으면 그대로 연결하고, 서버에 업데이트를 요청합니다. 버전을 낮추는 일은 없습니다.
- 작업 중에 접속하면 진행 중인 세션이 바로 열리고, 지금까지의 출력과 승인 요청이 이어집니다.
- 0.1.2 이하 서버에는 정기 업데이트가 없습니다. 앱에서 **서버 업데이트**를 한 번 눌러야 합니다.

## 앱 테마
첫 화면의 **설정** 탭에서 시스템, 라이트, 다크, 커스텀(메인 색상, 서브 색상)을 고릅니다.

## 주의
앱에서 새로 만드는 워크스페이스는 연결이 끊겨도 끝까지 진행하도록 **모두 자동 승인**이 기본입니다. 만들 때 바꿀 수 있습니다.

에이전트가 실행하는 명령은 승인 방식과 상관없이 **워크스페이스 안에만 쓸 수 있습니다**. 리눅스 커널의 Landlock과 seccomp로 막으며, 자식 프로세스에도 적용됩니다.
- **쓸 수 있는 곳:** 워크스페이스, 세션 전용 임시 폴더(`$TMPDIR`), 도구 캐시(`~/.cache/tether`), `/dev/shm`. 더 필요하면 워크스페이스 설정의 **추가 쓰기 폴더**에 넣습니다. `.git`이 폴더 밖에 있는 저장소(worktree 등)가 그렇습니다.
- **쓸 수 없는 곳:** 나머지 전부. 홈 폴더와 `/tmp`도 포함됩니다.
- **유닉스 소켓도 막습니다.** 그래서 세션에서 `docker`, `systemctl --user`, ssh-agent를 쓸 수 없습니다. 필요하면 아래의 **사용자 서비스 접근**을 켭니다. Python 3.14의 `multiprocessing`은 `fork` 방식을 지정해야 합니다.
- **Linux 6.2 이상과 Landlock이 필요합니다.** 없는 서버에서는 명령을 실행하지 않고 이유를 알립니다.
- **홈 폴더처럼 넓은 폴더**나 `~/.ssh`처럼 보호된 폴더는 워크스페이스로 등록할 수 없습니다.

워크스페이스 설정의 **사용자 서비스 접근**(기본 꺼짐)을 켜면 그 워크스페이스의 명령이 `systemctl --user`를 쓰고 `~/.config/systemd/user`에 유닛을 만들 수 있습니다. `docker`, ssh-agent 등 다른 유닉스 소켓도 함께 열립니다.
- **켠 워크스페이스에서는 밖에 쓰는 것을 막는다고 보장할 수 없습니다.** systemd가 대신 실행하는 프로그램은 제한을 받지 않아, 그 계정의 다른 폴더와 서비스까지 바꿀 수 있습니다.
- 끄면 다음 명령부터 막힙니다. 이미 시작한 서비스는 계속 돌므로 직접 중지해야 합니다.

막지 못하는 것도 있습니다. 명령은 계정이 읽을 수 있는 파일을 모두 읽고 인터넷에 보낼 수 있으며, 본인 소유 파일의 권한과 수정 시각을 바꿀 수 있고, SSH 키를 읽어 다른 곳에 접속할 수 있습니다. 중요한 자료가 있는 계정보다 전용 계정을 쓰는 편이 안전합니다.

## 요청이 몰릴 때
- 모델마다 프로파일의 **슬롯 수**만큼만 동시에 보내고, 나머지는 온 순서대로 기다립니다. 세션에 "모델 차례 대기 중"으로 보입니다.
- 다른 세션의 모델이 메모리를 쓰고 있으면 그 작업이 끝날 때까지 기다립니다.
- 동시에 진행하는 세션은 64개, 세션마다 대기열은 50개, 접속은 64개까지입니다. 넘으면 거절하고 이유를 알립니다.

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
