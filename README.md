# Tether

로컬 LLM으로 코딩 에이전트를 돌리는 리눅스 서버 데몬과, 그것을 조작하는 안드로이드 앱입니다.

- 앱과 서버는 **SSH로만** 연결합니다. 공개키 인증만 지원하며 데몬은 네트워크 포트를 열지 않습니다.
- 대화와 도구 실행은 서버가 맡습니다. 앱을 끄거나 연결이 끊겨도 작업은 계속되고, 다시 접속하면 이어집니다.
- 접속에 성공하면 앱이 이 저장소의 [릴리스](https://github.com/kyj9447/tether/releases)에서 서버를 받아 서명과 해시를 확인하고 설치합니다. sudo는 필요 없습니다.
- 모델 백엔드, 카탈로그, effort별 컨텍스트 등을 앱에서 설정합니다. 모델이 꺼져 있어도 가짜 모델로 시험할 수 있습니다.

지원: 서버는 Linux x86_64(ARM64 빌드는 실행 시험 전), 앱은 Android 9 이상(Android 12에서 시험).

## 앱 설치
1. 휴대폰에서 [최신 릴리스](https://github.com/kyj9447/tether/releases/latest)의 `tether-버전.apk`를 받아 엽니다. 브라우저의 "출처를 알 수 없는 앱 설치"를 허용해야 합니다.
2. 앱에서 서버 주소와 계정을 넣고 SSH 키를 만들거나 가져옵니다.
3. 공개키를 서버에 등록하고 접속합니다. 서버 프로그램은 자동으로 설치됩니다.

APK 서명 인증서 SHA-256: `68c7604d38b32f4565024b65ce40dafe53e3972129e730b8ffe8a06d37c174a4`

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
