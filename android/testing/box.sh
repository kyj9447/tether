#!/bin/sh
# 앱 시험용 sshd 컨테이너. 127.0.0.1 에만 열고, 키는 매번 새로 만들어 저장소 밖에 둔다.
# 서버 쪽 시험 이미지(server/testing/Containerfile.sshd)를 쓰되, 공개키 등록 시험을 위해 ~/.ssh/authorized_keys 도 읽게 한다.
# 사용: box.sh start|stop|cut|rotate-host NAME [PORT]
set -eu
cmd=${1:?}; name=${2:?}; port=${3:-}
ctr=tether-test-app-$name
image=localhost/tether-test-app-sshd
here=$(cd "$(dirname "$0")" && pwd)
dir=$HOME/.cache/tether-dev/android/box/$name
case $cmd in
    start)
        podman rm -f -t 1 "$ctr" >/dev/null 2>&1 || true
        podman build -q -t $image -f "$here/../../server/testing/Containerfile.sshd" "$here/../../server/testing" >&2
        rm -rf "$dir"; mkdir -p "$dir"; chmod 700 "$dir"
        ssh-keygen -q -t ed25519 -N '' -C tether-test -f "$dir/id"
        ssh-keygen -q -t ed25519 -N '' -C '' -f "$dir/host"
        podman create --name "$ctr" --hostname tether-test --init -p "127.0.0.1:${port}:22" $image /usr/sbin/sshd -D -e >/dev/null
        podman cp "$dir/host" "$ctr:/etc/ssh/ssh_host_ed25519_key"
        podman cp "$dir/id.pub" "$ctr:/root/id.pub"
        podman start "$ctr" >/dev/null
        podman exec "$ctr" sh -c 'chown root:root /etc/ssh/ssh_host_ed25519_key; chmod 600 /etc/ssh/ssh_host_ed25519_key
            sed -i "s|^AuthorizedKeysFile.*|AuthorizedKeysFile .ssh/authorized_keys|" /etc/ssh/sshd_config; echo "SetEnv TETHER_TEST_ADAPTERS=1" >>/etc/ssh/sshd_config
            install -d -m 700 -o dev -g dev /home/dev/.ssh; install -m 600 -o dev -g dev /root/id.pub /home/dev/.ssh/authorized_keys; kill -HUP $(pidof -s sshd)'
        p=$(podman port "$ctr" 22/tcp | head -n 1); i=0
        until ssh -F /dev/null -i "$dir/id" -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes -o StrictHostKeyChecking=accept-new \
            -o "UserKnownHostsFile=$dir/known" -p "${p##*:}" dev@127.0.0.1 true 2>/dev/null; do i=$((i + 1)); [ $i -lt 60 ] || exit 1; sleep 0.3; done
        printf '{"port":%s,"key":"%s","container":"%s","fingerprint":"%s"}\n' "${p##*:}" "$dir/id" "$ctr" "$(ssh-keygen -lf "$dir/host.pub" | cut -d' ' -f2)" ;;
    # 접속을 맡은 sshd 자식만 죽인다. 데몬(다른 세션)은 계속 돈다.
    cut) podman exec "$ctr" pkill -KILL -f '^sshd: dev' || true ;;
    rotate-host) podman exec "$ctr" sh -c 'rm -f /etc/ssh/ssh_host_ed25519_key; ssh-keygen -q -t ed25519 -N "" -f /etc/ssh/ssh_host_ed25519_key; kill -HUP $(pidof sshd | tr " " "\n" | sort -n | head -1)' ;;
    stop) podman rm -f -t 1 "$ctr" >/dev/null 2>&1 || true; rm -rf "$dir" ;;
esac
