# Tether Android

SSH 하나로 서버의 `tether` 데몬에 붙는 앱입니다. 대화는 서버에서 돌고, 앱은 화면과 설정만 맡습니다. 규약은 `../docs/SPEC.md` 입니다.

| 모듈 | 맡은 일 |
|---|---|
| `ssh/` | SSH 클라이언트(순수 JVM). 접속, 명령, SFTP, 호스트 키 확인, Cloudflare Tunnel(WebSocket) 경유 |
| `design/` | 디자인 토큰과 부품. 색, 글자, 여백, 크기, 모서리는 `Tokens.kt` 에만 적습니다 |
| `keys/` | SSH 키 관리의 전부. 만들기, 가져오기, 보관, 삭제, 공개키 등록과 공유, 그 화면. 다른 모듈은 키 목록에서 고르기만 합니다 |
| `core/` | 서버와의 규약(순수 JVM). JSON-RPC, 재접속과 이벤트 동기화, 서명 확인, 설치, 양식, Markdown |
| `app/` | 연결, 대화, 설정 화면과 SQLite 캐시. 최소 Android 9(API 28), applicationId `dev.tether.app` |

- 화면과 부품은 `Tok.color.ink`, `Tok.space.md` 처럼 토큰을 가져다 씁니다. 다른 파일에 값을 직접 적으면 `TokensTest` 가 실패합니다.
- `keys/src/logic` 은 Android 가 필요 없는 부분이며, JVM 모듈의 시험도 이 소스를 씁니다.
- SSH 라이브러리는 `com.github.mwiede:jsch` 와 `bcprov` 입니다. 보안 provider 를 등록하거나 바꾸지 않아 Android 내장 BouncyCastle 과 부딪히지 않습니다.

## 빌드

JDK 21 과 Android SDK 36 이 필요합니다. 이 컴퓨터에서는 `. ~/.cache/tether-dev/android/env.sh` 로 환경을 잡습니다.

```sh
./gradlew :app:assembleDebug                                         # 서버를 GitHub 릴리스에서 받는 디버그 APK
./gradlew :app:assembleDebug -Ptether.bundleDir=/서버/배포/v0.1.2 \
    -Ptether.signingPub=../installer/dev-signing.pub                 # 개발용 서버 묶음을 넣은 디버그 APK
./gradlew :app:assembleRelease                                       # 축소한 릴리스 APK (서명 안 됨)
```

| Gradle 속성 | 뜻 |
|---|---|
| `tether.bundleDir` | `manifest.json`, `.sig`, 바이너리가 있는 폴더. 디버그 APK 에만 넣습니다 |
| `tether.releaseBaseUrl` | 서버 프로그램을 내려받을 주소. 비어 있으면 묶음을 씁니다 |
| `tether.serverVersion` | 주소를 쓸 때 받을 버전 |
| `tether.signingPub` | 배포 서명 공개키 파일. 기본은 정식 배포용 `../installer/release-signing.pub` |

`bootstrap.sh` 와 서명 공개키는 빌드할 때 `../installer` 에서 복사합니다.

## 설치와 첫 실행

```sh
adb -s 기기번호 install -r app/build/outputs/apk/debug/app-debug.apk
```

1. **키 관리**에서 키를 준비합니다.
   - **새 키 만들기**: Ed25519(기본), ECDSA P-256, RSA 4096. 화면의 명령을 서버에서 한 번 실행해 공개키를 등록합니다.
   - **기존 키 가져오기**: 파일이나 붙여넣기. OpenSSH 형식이며 키 암호를 지원합니다.
1. **SSH 연결 추가**에서 호스트, 포트, 사용자를 적고 저장된 키 가운데 하나를 고릅니다. **Cloudflare Tunnel 로 접속**을 켜면 포트 대신 터널의 호스트 이름만 씁니다.
2. 처음 보는 호스트 지문을 확인하면 고정합니다. 나중에 바뀌면 접속을 차단합니다.
3. 접속에 성공하면 서버 확인, 서명 확인, 설치, 시작, 상태 확인까지 자동으로 진행합니다.
4. **백엔드 추가 → 모델 설치 → 프로파일** 순서로 고르면 서버가 설치하고 등록합니다.

접속은 공개키 인증만 씁니다. 개인키는 Android Keystore 키로 암호화해 저장하고, 백업에서 빼며, 내보내는 화면이 없습니다. 이미 접속되는 SSH 연결이 있으면 새 공개키를 그 접속으로 등록할 수 있습니다. 새 키로 로그인되는지까지 확인하며, 기존 줄은 지우지 않습니다. 연결이 쓰는 키는 연결 편집에서 바꿉니다.

## 시험

```sh
./gradlew :ssh:test :keys:testDebugUnitTest :design:testDebugUnitTest :core:test   # 단위 시험
./gradlew :app:testDebugUnitTest         # 저장소와 화면(Robolectric). 그림은 app/build/screens
./gradlew :core:integrationTest -Ptether.bundleDir=...   # podman sshd 컨테이너와 실제 서버로 전체 흐름
./gradlew :app:lintDebug

./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
testing/device.sh 기기번호                # 기기의 Keystore, 키 생성/가져오기, 컨테이너 로그인
```

컨테이너 이름은 `tether-test-app-` 로 시작하고 127.0.0.1 에만 엽니다. 시험용 키는 매번 새로 만들어 `~/.cache/tether-dev/android/box` 에 둡니다. 실제 `~/.ssh` 나 호스트의 sshd 는 쓰지 않습니다.

화면을 손으로 볼 때는 `testing/box.sh start 이름` 의 포트를 `adb reverse tcp:포트 tcp:포트` 로 잇고, `box.sh cut 이름` 으로 접속을 끊고, `box.sh rotate-host 이름` 으로 호스트 키를 바꿉니다.

## 알려진 제한

- 알림이 없습니다. 앱이 뒤로 가면 2분 뒤 접속을 닫습니다. 제조사가 앱을 먼저 얼리면 다시 열 때 닫고 새로 접속합니다. 서버의 작업은 계속 돌고, 돌아오면 빠진 부분부터 이어 받습니다.
- 접속이 없을 때는 받아 둔 대화와 설정을 보고 설정 초안을 고칠 수 있지만, 전송과 적용은 접속해야 합니다.
- 휴대폰에는 긴 도구 출력을 잘라서 보관합니다. 전체는 서버에 있습니다.
- 그림은 서버가 만든 축소본으로 보입니다. 원본은 눌렀을 때만 파일로 받고, 화면에는 줄여서 그립니다.
- 변경 기록의 요약은 서버가 준 설정 경로를 그대로 보입니다.
- 릴리스 APK 는 서명하지 않습니다. 배포할 때 저장소 밖의 키로 서명하세요.
