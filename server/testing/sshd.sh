#!/bin/sh
# 시험용 SSH 서버 컨테이너. 공개키 인증만 받는다. 127.0.0.1 에만 연다.
# 사용:
#   sshd.sh start [--name NAME] [--port PORT] [--systemd [--linger]] [--product]  → 접속 정보 JSON 한 줄
#       --product 가 없으면 데몬이 시험용 가짜 모델을 쓸 수 있다
#   sshd.sh info  [--name NAME]
#   sshd.sh stop  [--name NAME]                            컨테이너와 키 삭제
# TETHER_TEST_BASE 에 다른 배포판 이미지를 주면 그 위에서 시험한다 (예: docker.io/library/ubuntu:26.04)
# 키는 실행할 때마다 새로 만들며 ~/.cache/tether-dev/server/sshd/<이름>/ 에만 둔다.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
cmd=${1:-}
[ $# -gt 0 ] && shift
name=default port= systemd=no linger=no product=no
while [ $# -gt 0 ]; do
    case $1 in
        --name) name=$2; shift 2 ;;
        --port) port=$2; shift 2 ;;
        --systemd) systemd=yes; shift ;;
        --linger) linger=yes; shift ;;
        --product) product=yes; shift ;;
        *) echo "알 수 없는 옵션: $1" >&2; exit 2 ;;
    esac
done
case $name in ''|*[!A-Za-z0-9_-]*) echo "이름이 잘못됐습니다" >&2; exit 2 ;; esac
image=localhost/tether-test-sshd${TETHER_TEST_BASE:+-other}
ctr=tether-test-sshd-$name
dir=${TETHER_DEV_CACHE:-$HOME/.cache/tether-dev/server}/sshd/$name

info() {
    p=$(podman port "$ctr" 22/tcp | head -n 1)
    printf '{"host":"127.0.0.1","port":%s,"user":"dev","key":"%s","known_hosts":"%s","fingerprint":"%s","container":"%s"}\n' \
        "${p##*:}" "$dir/id_ed25519" "$dir/known_hosts" "$(ssh-keygen -lf "$dir/host_key.pub" | cut -d' ' -f2)" "$ctr"
}

case $cmd in
    start)
        podman container exists "$ctr" && { echo "이미 실행 중입니다: $ctr (먼저 stop)" >&2; exit 1; }
        podman build -q ${TETHER_TEST_BASE:+--build-arg BASE=$TETHER_TEST_BASE} -t $image -f "$here/Containerfile.sshd" "$here" >&2
        rm -rf "$dir"
        mkdir -p "$dir/authorized_keys"
        chmod 700 "$dir"
        ssh-keygen -q -t ed25519 -N '' -C tether-test -f "$dir/id_ed25519"
        ssh-keygen -q -t ed25519 -N '' -C '' -f "$dir/host_key"
        cp "$dir/id_ed25519.pub" "$dir/authorized_keys/dev"
        chmod 755 "$dir/authorized_keys"
        chmod 644 "$dir/authorized_keys/dev"
        if [ $systemd = yes ]; then set -- --systemd=always $image /sbin/init; else set -- --init $image /usr/sbin/sshd -D -e; fi
        # 볼륨 대신 복사하므로 호스트 파일을 컨테이너가 바꿀 수 없다
        podman create --name "$ctr" --hostname tether-test -p "127.0.0.1:${port}:22" "$@" >/dev/null
        podman cp "$dir/host_key" "$ctr:/etc/ssh/ssh_host_ed25519_key"
        podman cp "$dir/authorized_keys" "$ctr:/etc/ssh/authorized_keys"
        if [ $product = no ]; then
            # SSH 로 직접 띄운 데몬과 systemd 사용자 서비스 양쪽에 전한다
            { cat "$here/sshd_config"; echo 'SetEnv TETHER_TEST_ADAPTERS=1'; } >"$dir/sshd_config"
            echo 'TETHER_TEST_ADAPTERS=1' >"$dir/99-tether.conf"
            podman cp "$dir/sshd_config" "$ctr:/etc/ssh/sshd_config"
            podman cp "$dir/99-tether.conf" "$ctr:/etc/environment.d/99-tether.conf"
        fi
        podman start "$ctr" >/dev/null
        podman exec "$ctr" sh -c 'chown -R root:root /etc/ssh; chmod 600 /etc/ssh/ssh_host_ed25519_key; mkdir -p /run/sshd'
        p=$(podman port "$ctr" 22/tcp | head -n 1)
        printf '[127.0.0.1]:%s %s\n' "${p##*:}" "$(cut -d' ' -f1,2 "$dir/host_key.pub")" >"$dir/known_hosts"
        i=0
        until ssh -F /dev/null -i "$dir/id_ed25519" -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes \
            -o StrictHostKeyChecking=yes -o "UserKnownHostsFile=$dir/known_hosts" -p "${p##*:}" dev@127.0.0.1 true 2>"$dir/err"; do
            i=$((i + 1))
            [ $i -lt 60 ] || { cat "$dir/err" >&2; podman logs "$ctr" >&2; exit 1; }
            sleep 0.5
        done
        if [ $linger = yes ]; then podman exec "$ctr" loginctl enable-linger dev; fi
        info ;;
    info) info ;;
    stop)
        podman rm -f -t 2 "$ctr" >/dev/null 2>&1 || true
        rm -rf "$dir" ;;
    *) sed -n '2,8p' "$0" >&2; exit 2 ;;
esac
