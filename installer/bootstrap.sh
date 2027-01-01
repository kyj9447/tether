#!/bin/sh
# Tether 서버 설치 스크립트 (POSIX sh).
# 사용: ssh HOST sh -s -- <probe|fetch-text|install> [옵션]  < bootstrap.sh
# stdout 은 NDJSON 전용이다. 진단은 stderr 로만 보낸다. sudo 를 쓰지 않는다.
#
# 본문 전체를 함수로 감싸고 마지막 줄에서 호출하므로, 전송이 중간에 끊긴
# 스크립트는 아무 일도 하지 않는다.

set -u
umask 077
LC_ALL=C
export LC_ALL

# ---------------------------------------------------------------- 출력

# JSON 문자열 본문으로 변환 (제어 문자는 공백으로)
esc() {
    printf '%s' "$1" | tr '\000-\037\177' ' ' | sed 's/\\/\\\\/g; s/"/\\"/g'
}

qstr() { printf '"%s"' "$(esc "$1")"; }
qnull() { if [ -n "$1" ]; then qstr "$1"; else printf 'null'; fi; }

step() { # name state message
    printf '{"type":"step","name":"%s","state":"%s","message":%s}\n' "$1" "$2" "$(qstr "$3")"
}

result_ok() { # message
    printf '{"type":"result","ok":true,"version":%s,"message":%s}\n' "$(qstr "$VERSION")" "$(qstr "$1")"
}

result_fail() { # code message [rolled_back]
    printf '{"type":"result","ok":false,"code":"%s","message":%s,"rolled_back":%s}\n' "$1" "$(qstr "$2")" "${3:-false}"
}

die() { # step code message
    [ -n "$1" ] && step "$1" error "$3"
    result_fail "$2" "$3"
    exit 1
}

have() { command -v "$1" >/dev/null 2>&1; }

# ---------------------------------------------------------------- 환경

setup_paths() {
    HOME=${HOME:-$(cd ~ 2>/dev/null && pwd)}
    export HOME
    if [ -n "${TETHER_HOME:-}" ]; then
        SHARE=$TETHER_HOME/share
        STATE=$TETHER_HOME/state
        USE_SYSTEMD=no
    else
        SHARE=$HOME/.local/share/tether
        STATE=$HOME/.local/state/tether
        USE_SYSTEMD=auto
    fi
    if [ -z "${XDG_RUNTIME_DIR:-}" ] && [ -d "/run/user/$(id -u)" ]; then
        XDG_RUNTIME_DIR=/run/user/$(id -u)
        export XDG_RUNTIME_DIR
    fi
}

systemd_user_ok() {
    have systemctl || return 1
    systemctl --user show-environment >/dev/null 2>&1
}

linger_on() {
    [ -e "/var/lib/systemd/linger/$(id -un)" ]
}

find_downloader() {
    if have curl; then echo curl; elif have wget; then echo wget; fi
}

sha256_of() { # file
    if have sha256sum; then sha256sum <"$1" | cut -d' ' -f1
    elif have shasum; then shasum -a 256 <"$1" | cut -d' ' -f1
    elif have openssl; then openssl dgst -sha256 <"$1" | sed 's/^.*= *//'
    else return 1; fi
}

size_of() { # file
    if [ -f "$1" ]; then wc -c <"$1" | tr -d ' '; else echo 0; fi
}

free_bytes() { # 존재하는 가장 가까운 상위 폴더 기준
    d=$1
    while [ ! -d "$d" ] && [ "$d" != / ]; do d=$(dirname "$d"); done
    df -Pk "$d" 2>/dev/null | awk 'NR==2 {printf "%.0f", $4 * 1024}'
}

# version --json 출력에서 버전만 뽑는다
version_of() { # binary
    [ -x "$1" ] || return 1
    "$1" version --json 2>/dev/null | sed -n 's/.*"version" *: *"\([^"]*\)".*/\1/p' | head -n 1
}

check_url() {
    case $1 in
        http://?*|https://?*) return 0 ;;
        *) return 1 ;;
    esac
}

# ---------------------------------------------------------------- probe

# 설치 전에 보여 줄 하드웨어. 모르는 것은 비워 둔다
probe_hardware() {
    osn=$(sed -n 's/^PRETTY_NAME=//p' /etc/os-release 2>/dev/null | tr -d '"' | head -n 1)
    cpu=$(sed -n 's/^model name[[:space:]]*: //p' /proc/cpuinfo 2>/dev/null | head -n 1)
    thr=$(getconf _NPROCESSORS_ONLN 2>/dev/null) || thr=
    case $thr in ''|*[!0-9]*) thr=0 ;; esac
    ram=$(awk '/^MemTotal:/ { printf "%.0f", $2 * 1024 }' /proc/meminfo 2>/dev/null)
    gpus=
    npu=
    add_gpu() { # 이름 전용메모리 공유메모리
        gpus="$gpus${gpus:+,}{\"name\":$(qstr "$1"),\"total\":${2:-0},\"shared_total\":${3:-null}}"
    }
    if have nvidia-smi; then
        nv=$(nvidia-smi --query-gpu=name,memory.total --format=csv,noheader,nounits 2>/dev/null) || nv=
        while IFS=, read -r n m; do
            m=$(printf %s "$m" | tr -cd 0-9)
            [ -n "$m" ] && add_gpu "$n" "$((m * 1048576))" ""
        done <<EOF
$nv
EOF
    fi
    for d in /sys/class/drm/card[0-9]*/device; do
        [ -r "$d/mem_info_vram_total" ] || continue
        case $d in *-*) continue ;; esac
        v=$(cat "$d/mem_info_vram_total")
        g=$(cat "$d/mem_info_gtt_total" 2>/dev/null) || g=
        n=$(cat "$d/product_name" 2>/dev/null) || n=
        if [ "$v" -lt 17179869184 ] && [ "${g:-0}" -gt "$((v * 2))" ]; then
            case $cpu in *" w/ "*) [ -n "$n" ] || n="AMD ${cpu##* w/ }" ;; esac
        else
            g=
        fi
        add_gpu "${n:-AMD GPU}" "$v" "$g"
    done
    for d in /sys/class/accel/accel*/device; do
        [ "$(cat "$d/vendor" 2>/dev/null)" = 0x1022 ] && npu="AMD $(cat "$d/vbnv" 2>/dev/null || echo NPU)"
    done
    return 0
}

cmd_probe() {
    os=$(uname -s | tr 'A-Z' 'a-z')
    arch=$(uname -m)
    target=
    if [ "$os" = linux ]; then
        case $arch in
            x86_64|amd64) target=x86_64-unknown-linux-musl ;;
            aarch64|arm64) target=aarch64-unknown-linux-musl ;;
        esac
    fi
    sha=false
    if have sha256sum || have shasum || have openssl; then sha=true; fi
    su=false
    systemd_user_ok && su=true
    li=false
    linger_on && li=true
    fb=$(free_bytes "$SHARE")
    inst=$(version_of "$SHARE/current/tether")
    probe_hardware
    printf '{"type":"probe","os":%s,"arch":%s,"target":%s,"home":%s,"downloader":%s,"sha256":%s,"systemd_user":%s,"linger":%s,"free_bytes":%s,"installed_version":%s,"os_name":%s,"cpu":%s,"threads":%s,"memory_bytes":%s,"gpus":[%s],"npu":%s}\n' \
        "$(qstr "$os")" "$(qstr "$arch")" "$(qnull "$target")" "$(qstr "$HOME")" \
        "$(qnull "$(find_downloader)")" "$sha" "$su" "$li" "${fb:-0}" "$(qnull "$inst")" \
        "$(qnull "$osn")" "$(qnull "$cpu")" "${thr:-0}" "${ram:-0}" "$gpus" "$(qnull "$npu")"
}

# ---------------------------------------------------------------- fetch-text

cmd_fetch_text() {
    url=
    while [ $# -gt 0 ]; do
        case $1 in
            --url) url=${2:-}; shift ;;
            *) result_fail invalid_args "알 수 없는 옵션입니다: $1"; exit 2 ;;
        esac
        shift
    done
    check_url "$url" || { result_fail invalid_args "http 또는 https 주소가 필요합니다"; exit 2; }
    max=1048576
    tmp=$(mktemp "${TMPDIR:-/tmp}/tether-text.XXXXXX") || { result_fail internal "임시 파일을 만들 수 없습니다"; exit 1; }
    trap 'rm -f "$tmp" "$tmp.rc"' EXIT
    trap 'exit 1' HUP INT TERM
    # 크기 제한을 넘으면 head 가 닫으므로 종료 코드는 따로 기록한다
    case $(find_downloader) in
        curl) { curl -fsSL --proto '=http,https' --connect-timeout 15 --max-time 60 -- "$url"; echo $? >"$tmp.rc"; } | head -c $((max + 1)) >"$tmp" ;;
        wget) { wget -q -T 30 -O - -- "$url"; echo $? >"$tmp.rc"; } | head -c $((max + 1)) >"$tmp" ;;
        *) result_fail no_downloader "서버에 curl 또는 wget 이 없습니다"; exit 1 ;;
    esac
    if [ "$(size_of "$tmp")" -gt "$max" ]; then
        result_fail too_large "내용이 1 MiB 를 넘습니다"; exit 1
    fi
    if [ "$(cat "$tmp.rc" 2>/dev/null)" != 0 ]; then
        result_fail download_failed "내려받지 못했습니다: $url"; exit 1
    fi
    if have base64; then b=$(base64 <"$tmp" | tr -d '\r\n')
    elif have openssl; then b=$(openssl base64 <"$tmp" | tr -d '\r\n')
    else result_fail internal "base64 도구가 없습니다"; exit 1; fi
    printf '{"type":"text","base64":"%s"}\n' "$b"
}

# ---------------------------------------------------------------- 잠금

proc_start() { # pid → 시작 시각 (PID 재사용 구분)
    sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | cut -d' ' -f20
}

take_lock() {
    LOCK=$SHARE/install.lock
    n=0
    while ! mkdir "$LOCK" 2>/dev/null; do
        owner=$(cat "$LOCK/owner" 2>/dev/null)
        opid=${owner%% *}
        ostart=${owner#* }
        if [ -n "$opid" ] && [ "$(proc_start "$opid")" = "$ostart" ]; then
            result_fail locked "다른 설치가 진행 중입니다"
            exit 1
        fi
        # 소유자 기록이 아직 없을 수 있으므로 잠깐 기다렸다가 정리한다
        n=$((n + 1))
        [ "$n" -ge 2 ] && rm -rf "$LOCK"
        [ "$n" -gt 10 ] && { result_fail locked "설치 잠금을 얻지 못했습니다"; exit 1; }
        sleep 1
    done
    printf '%s %s\n' "$$" "$(proc_start $$)" >"$LOCK/owner"
    trap 'rm -rf "$LOCK"' EXIT
    trap 'exit 1' HUP INT TERM PIPE
}

# ---------------------------------------------------------------- 데몬 제어

# 종료 코드: 0 실행 중, 3 실행 중 아님, 그 외 오류. 버전은 RUNNING 에.
daemon_running() { # binary
    RUNNING=
    [ -S "$STATE/daemon.sock" ] || return 3
    out=$("$1" cli --no-start hello --json 2>/dev/null)
    rc=$?
    [ $rc -eq 0 ] || return $rc
    RUNNING=$(printf '%s' "$out" | sed -n 's/.*"server_version" *: *"\([^"]*\)".*/\1/p' | head -n 1)
    return 0
}

wait_stopped() { # binary
    i=0
    while [ $i -lt 40 ]; do
        daemon_running "$1"
        [ $? -eq 3 ] && return 0
        sleep 0.5 2>/dev/null || sleep 1
        i=$((i + 1))
    done
    return 1
}

# 새 버전 데몬이 응답 없이 남아 있으면, 우리가 설치한 실행 파일인지 확인하고 끝낸다
kill_stuck() { # version dir
    pid=$(sed -n '1s/ .*//p' "$STATE/daemon.lock" 2>/dev/null)
    case $pid in ''|*[!0-9]*) return 0 ;; esac
    exe=$(readlink "/proc/$pid/exe" 2>/dev/null)
    case $exe in
        "$1/tether"|"$1/tether (deleted)") kill -9 "$pid" 2>/dev/null ;;
    esac
    return 0
}

write_unit() {
    dir=${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user
    mkdir -p "$dir" || return 1
    cat >"$dir/tether.service.tmp" <<'UNIT'
[Unit]
Description=Tether 에이전트 데몬

[Service]
Type=simple
Environment=TETHER_SYSTEMD=1
ExecStart=%h/.local/share/tether/current/tether daemon
Restart=on-failure
RestartSec=2
TimeoutStopSec=30
KillMode=mixed
UMask=0077

[Install]
WantedBy=default.target
UNIT
    mv -f "$dir/tether.service.tmp" "$dir/tether.service" || return 1
    systemctl --user daemon-reload >&2 || return 1
    systemctl --user enable tether.service >&2 || return 1
}

drop_unit() {
    f=${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user/tether.service
    [ -e "$f" ] || return 0
    systemctl --user disable tether.service >/dev/null 2>&1
    rm -f "$f"
    systemctl --user daemon-reload >/dev/null 2>&1
}

start_current() {
    if [ "$USE_SYSTEMD" = yes ]; then
        systemctl --user reset-failed tether.service >/dev/null 2>&1
    fi
    TETHER_INSTALLING=1 "$SHARE/current/tether" daemon --detach >&2
}

point_current() { # versions 아래 폴더 이름
    rm -f "$SHARE/current.new"
    ln -s "versions/$1" "$SHARE/current.new" || return 1
    mv -Tf "$SHARE/current.new" "$SHARE/current" 2>/dev/null && return 0
    rm -f "$SHARE/current.new"
    ln -sfn "versions/$1" "$SHARE/current"
}

# ---------------------------------------------------------------- install

download() {
    part=$SHARE/downloads/$SHA256.part
    mkdir -p "$SHARE/downloads"
    if [ -n "$FILE" ]; then
        step download start "올린 파일을 사용합니다"
        [ -f "$FILE" ] || die download file_missing "파일이 없습니다: $FILE"
        SRC=$FILE
        step download ok "파일을 확인했습니다"
        return
    fi
    step download start "내려받는 중"
    SRC=$part
    [ "$(size_of "$part")" -gt "$SIZE" ] && rm -f "$part"
    if [ "$(size_of "$part")" -ne "$SIZE" ]; then
        dl=$(find_downloader)
        [ -n "$dl" ] || die download no_downloader "서버에 curl 또는 wget 이 없습니다. SFTP 설치를 사용하세요"
        ok=no
        try=0
        while [ $try -lt 3 ]; do
            try=$((try + 1))
            if [ "$dl" = curl ]; then
                curl -fsSL --proto '=http,https' --connect-timeout 15 --speed-limit 1 --speed-time 60 \
                    --max-filesize "$SIZE" -C - -o "$part" -- "$URL" >&2
            else
                wget -q -T 60 -c -O "$part" -- "$URL" >&2
            fi
            rc=$?
            if [ $rc -eq 0 ] && [ "$(size_of "$part")" -eq "$SIZE" ]; then ok=yes; break; fi
            # 이어받기를 지원하지 않거나 크기가 넘으면 처음부터
            if [ $rc -eq 33 ] || [ $rc -eq 63 ] || [ $rc -eq 0 ] || [ "$(size_of "$part")" -gt "$SIZE" ]; then rm -f "$part"; fi
            [ $try -lt 3 ] && sleep 1
        done
        [ $ok = yes ] || die download download_failed "내려받지 못했습니다. 다시 실행하면 이어받습니다"
    fi
    step download ok "내려받았습니다"
}

verify() {
    step verify start "무결성 확인 중"
    if [ "$(size_of "$SRC")" -ne "$SIZE" ]; then
        [ -z "$FILE" ] && rm -f "$SRC"
        die verify size_mismatch "파일 크기가 다릅니다"
    fi
    h=$(sha256_of "$SRC") || die verify no_sha256 "SHA-256 도구가 없습니다"
    if [ "$h" != "$SHA256" ]; then
        [ -z "$FILE" ] && rm -f "$SRC"
        die verify hash_mismatch "SHA-256 이 일치하지 않습니다"
    fi
    step verify ok "SHA-256 이 일치합니다"
}

unpack() {
    step unpack start "설치 중"
    # 임시 폴더에서 완성하고 실행까지 확인한 뒤 제자리로 옮긴다
    stage=$SHARE/versions/.stage-$VERSION
    rm -rf "$stage"
    mkdir -p "$stage" || die unpack internal "설치 폴더를 만들 수 없습니다"
    cp "$SRC" "$stage/tether" && chmod 755 "$stage/tether" || { rm -rf "$stage"; die unpack internal "실행 파일을 쓸 수 없습니다"; }
    # 복사 중 바뀌지 않았는지 최종 파일로 다시 확인
    [ "$(sha256_of "$stage/tether")" = "$SHA256" ] || { rm -rf "$stage"; die unpack hash_mismatch "복사한 파일이 일치하지 않습니다"; }
    v=$(version_of "$stage/tether")
    if [ "$v" != "$VERSION" ]; then
        rm -rf "$stage"
        die unpack version_mismatch "실행 파일을 실행할 수 없거나 버전이 다릅니다 (${v:-실행 실패})"
    fi
    if [ -d "$VDIR" ]; then
        # 같은 버전의 다른 빌드: 되돌릴 수 있게 남겨 둔다
        rm -rf "$VDIR.prev"
        cp -Rp "$VDIR" "$VDIR.prev" || die unpack internal "이전 빌드를 보관할 수 없습니다"
        [ "$CUR" = "$VERSION" ] && PREV=$VERSION.prev
        mv -f "$stage/tether" "$VDIR/tether" || die unpack internal "실행 파일을 바꿀 수 없습니다"
        rm -rf "$stage"
    else
        mv "$stage" "$VDIR" || die unpack internal "설치 폴더를 옮길 수 없습니다"
    fi
    REPLACED=yes
    rm -f "$SHARE/downloads/$SHA256.part"
    step unpack ok "설치 파일을 준비했습니다"
}

health() { # 기대 버전, 시도 횟수
    i=0
    while [ $i -lt "$2" ]; do
        if daemon_running "$SHARE/current/tether" && [ "$RUNNING" = "$1" ]; then return 0; fi
        sleep 0.5 2>/dev/null || sleep 1
        i=$((i + 1))
    done
    return 1
}

roll_back() {
    "$SHARE/current/tether" cli --no-start shutdown --force >/dev/null 2>&1
    [ "$USE_SYSTEMD" = yes ] && systemctl --user stop tether.service >/dev/null 2>&1
    kill_stuck "$VDIR"
    if [ -n "$PREV" ] && [ -x "$SHARE/versions/$PREV/tether" ]; then
        if [ "$PREV" = "$VERSION.prev" ]; then
            # 같은 버전의 이전 빌드를 제자리로
            cp -p "$VDIR.prev/tether" "$VDIR/tether.old" && mv -f "$VDIR/tether.old" "$VDIR/tether"
            point_current "$VERSION" || return 1
        else
            point_current "$PREV" || return 1
        fi
        start_current || RB_NOTE=" (이전 버전의 데몬도 시작하지 못했습니다)"
        return 0
    fi
    rm -f "$SHARE/current"
    [ "$USE_SYSTEMD" = yes ] && systemctl --user disable tether.service >/dev/null 2>&1
    return 1
}

# 전환 전에 멈추는 경우: 같은 버전의 빌드를 바꿔 놓았다면 원래 파일로 돌린다
undo_replace() {
    [ "$PREV" = "$VERSION.prev" ] || return 0
    cp -p "$VDIR.prev/tether" "$VDIR/tether.old" && mv -f "$VDIR/tether.old" "$VDIR/tether"
}

stop_running() { # binary
    # 막 종료 중이거나 시작 중인 데몬은 잠깐 응답하지 않을 수 있다
    n=0
    while :; do
        daemon_running "$1"
        rc=$?
        if [ $rc -eq 0 ] || [ $rc -eq 3 ] || [ $n -ge 10 ]; then break; fi
        n=$((n + 1))
        sleep 1
    done
    [ $rc -eq 3 ] && return 0
    if [ $rc -ne 0 ]; then
        undo_replace
        die activate stop_failed "실행 중인 데몬이 응답하지 않습니다"
    fi
    if [ "$RUNNING" = "$VERSION" ] && [ $REPLACED = no ]; then return 0; fi
    "$1" cli --no-start shutdown >&2
    rc=$?
    if [ $rc -eq 4 ]; then
        undo_replace
        die activate busy "진행 중인 작업이 있어 전환하지 않았습니다. 작업이 끝난 뒤 다시 시도하세요"
    fi
    if [ $rc -ne 0 ] && [ $rc -ne 3 ]; then
        undo_replace
        die activate stop_failed "실행 중인 데몬을 멈출 수 없습니다"
    fi
    if ! wait_stopped "$1"; then
        undo_replace
        die activate stop_failed "실행 중인 데몬이 끝나지 않습니다"
    fi
}

cmd_install() {
    VERSION= SHA256= SIZE= URL= FILE=
    while [ $# -gt 0 ]; do
        case $1 in
            --version) VERSION=${2:-} ;;
            --sha256) SHA256=$(printf '%s' "${2:-}" | tr 'A-F' 'a-f') ;;
            --size) SIZE=${2:-} ;;
            --url) URL=${2:-} ;;
            --file) FILE=${2:-} ;;
            *) result_fail invalid_args "알 수 없는 옵션입니다: $1"; exit 2 ;;
        esac
        [ $# -ge 2 ] || { result_fail invalid_args "값이 없습니다: $1"; exit 2; }
        shift 2
    done
    case $VERSION in
        ''|.*|-*|*..*|*[!0-9A-Za-z.+-]*|*.prev) result_fail invalid_args "버전 형식이 잘못됐습니다"; exit 2 ;;
    esac
    case $SHA256 in *[!0-9a-f]*) SHA256= ;; esac
    [ ${#SHA256} -eq 64 ] || { result_fail invalid_args "sha256 형식이 잘못됐습니다"; exit 2; }
    case $SIZE in ''|0*|*[!0-9]*|????????????*) result_fail invalid_args "크기 형식이 잘못됐습니다"; exit 2 ;; esac
    if [ -n "$FILE" ]; then
        [ -z "$URL" ] || { result_fail invalid_args "--url 과 --file 은 함께 쓸 수 없습니다"; exit 2; }
        case $FILE in
            /*) ;;
            "~/"*) FILE=$HOME/${FILE#"~/"} ;;
            *) FILE=$HOME/$FILE ;;  # SFTP 상대 경로와 같은 기준
        esac
    else
        check_url "$URL" || { result_fail invalid_args "http 또는 https 주소가 필요합니다"; exit 2; }
    fi

    mkdir -p "$SHARE/versions" "$STATE" || { result_fail internal "설치 폴더를 만들 수 없습니다"; exit 1; }
    chmod 700 "$STATE"
    take_lock
    VDIR=$SHARE/versions/$VERSION
    REPLACED=no
    CUR=$(readlink "$SHARE/current" 2>/dev/null)
    CUR=${CUR##*/}
    # 되돌릴 버전. 전환 직후 끊긴 설치를 다시 실행해도 원래 이전 버전을 기억한다
    PREV=$CUR
    if [ "$CUR" = "$VERSION" ]; then
        PREV=$(readlink "$SHARE/previous" 2>/dev/null)
        PREV=${PREV##*/}
    fi

    if [ -x "$VDIR/tether" ] && [ "$(sha256_of "$VDIR/tether")" = "$SHA256" ]; then
        for s in download verify unpack; do step $s ok "이미 완료됐습니다"; done
    else
        fb=$(free_bytes "$SHARE")
        if [ -n "$fb" ] && [ "$fb" -lt $((SIZE * 3)) ]; then
            die download no_space "디스크 여유 공간이 부족합니다"
        fi
        download
        verify
        unpack
    fi

    step activate start "버전 전환 중"
    # 실행 중인 데몬은 그 데몬과 같은 빌드로 다룬다
    ctl=$VDIR/tether
    if [ "$PREV" = "$VERSION.prev" ]; then ctl=$VDIR.prev/tether
    elif [ -n "$CUR" ] && [ -x "$SHARE/versions/$CUR/tether" ]; then ctl=$SHARE/versions/$CUR/tether; fi
    stop_running "$ctl"
    if [ -n "$PREV" ] && [ "$PREV" != "$VERSION" ]; then
        rm -f "$SHARE/previous"
        ln -s "versions/$PREV" "$SHARE/previous"
    fi
    point_current "$VERSION" || die activate internal "current 링크를 바꿀 수 없습니다"
    step activate ok "버전 $VERSION 을 사용합니다"

    step start start "데몬 시작 중"
    if [ "$USE_SYSTEMD" = auto ]; then
        USE_SYSTEMD=no
        if systemd_user_ok; then
            if ! linger_on && have loginctl; then
                loginctl --no-ask-password enable-linger >/dev/null 2>&1
            fi
            # linger 없이는 마지막 SSH 세션이 끝날 때 사용자 서비스도 죽는다.
            # 그럴 바에는 세션과 분리된 백그라운드 프로세스가 작업을 지킨다.
            if linger_on && write_unit; then USE_SYSTEMD=yes; else drop_unit; fi
        fi
    fi
    tries=30
    if start_current; then
        if [ "$USE_SYSTEMD" = yes ]; then
            step start ok "systemd 사용자 서비스로 시작했습니다"
        else
            step start ok "백그라운드로 시작했습니다"
        fi
    else
        step start error "데몬을 시작하지 못했습니다"
        tries=2
    fi

    step health start "동작 확인 중"
    if health "$VERSION" $tries; then
        step health ok "정상 동작합니다"
        # 현재와 직전 버전만 남긴다
        for d in "$SHARE"/versions/*; do
            n=${d##*/}
            [ "$n" = "$VERSION" ] || [ "$n" = "$PREV" ] || rm -rf "$d"
        done
        result_ok "설치가 끝났습니다"
        exit 0
    fi
    rb=false
    RB_NOTE=
    if roll_back; then
        rb=true
        msg="새 버전이 정상 동작하지 않아 이전 버전으로 되돌렸습니다$RB_NOTE"
    else
        msg="새 버전이 정상 동작하지 않습니다. 되돌릴 이전 버전이 없습니다"
    fi
    step health error "$msg"
    result_fail health_failed "$msg" $rb
    exit 1
}

main() {
    setup_paths
    cmd=${1:-}
    [ $# -gt 0 ] && shift
    case $cmd in
        probe) cmd_probe ;;
        fetch-text) cmd_fetch_text "$@" ;;
        install) cmd_install "$@" ;;
        *) result_fail invalid_args "명령은 probe, fetch-text, install 중 하나입니다"; exit 2 ;;
    esac
}

main "$@" </dev/null; exit
