#!/usr/bin/env bash
set -Eeuo pipefail

: "${SERVER_JAR:?set SERVER_JAR to the patched Paper bundler JAR}"
: "${PLUGIN_JAR:?set PLUGIN_JAR to the disposable test plugin JAR}"
repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
for file in "$SERVER_JAR" "$PLUGIN_JAR"; do
  [[ "$file" = /* && -f "$file" && ! -L "$file" ]] || exit 2
done
[[ -d "$repo/tests/e2e/client/node_modules/minecraft-protocol" ]] || {
  echo 'Install the test client dependencies first' >&2
  exit 2
}
port=${FIESTA_TEST_PORT:-25673}
python3 - "$port" <<'PY'
import socket, sys
port = int(sys.argv[1])
assert 1024 <= port <= 65535
with socket.socket() as sock:
    sock.bind(('127.0.0.1', port))
PY
root=$(mktemp -d /tmp/fiesta-admission-paper-XXXXXX)
pid=
cleanup() {
  status=$?
  trap - EXIT HUP INT TERM
  if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
    kill -TERM -- "-$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  fi
  if [[ "$status" == 0 ]]; then rm -rf -- "$root"; else
    echo "Admission fixture retained at $root" >&2
    if [[ -f "$root/server.log" ]]; then
      python3 - "$root/server.log" <<'PY' >&2
import sys
from pathlib import Path
lines = Path(sys.argv[1]).read_text(errors='replace').splitlines()
for line in lines:
    if any(word in line for word in ('ADMISSION_', 'ERROR', 'Exception', 'lost connection')):
        print(line[-300:])
PY
    fi
  fi
  exit "$status"
}
trap cleanup EXIT HUP INT TERM
mkdir -p "$root/server/plugins"
cp -- "$SERVER_JAR" "$root/server/server.jar"
cp -- "$PLUGIN_JAR" "$root/server/plugins/FiestaTierE2E.jar"
printf 'eula=true\n' > "$root/server/eula.txt"
cat > "$root/server/server.properties" <<EOF
server-ip=127.0.0.1
server-port=$port
online-mode=false
level-name=world
level-seed=20261204
view-distance=3
simulation-distance=3
max-players=2
enable-query=false
enable-rcon=false
EOF
(cd "$root/server" && exec setsid timeout --kill-after=5s 120s nice -n 19 java \
  -XX:ActiveProcessorCount=2 -Xms512M -Xmx1G -Dfiesta.test.mode=admission \
  -Dfiesta.test.release="$root/release" -Dfiesta.test.result="$root/result" \
  -jar server.jar nogui) > "$root/server.log" 2>&1 &
pid=$!
wait_for() {
  for _ in $(seq 1 600); do
    if grep -Fq "$1" "$root/result" 2>/dev/null; then return; fi
    kill -0 "$pid" 2>/dev/null || return 1
    sleep 0.2
  done
  return 1
}
wait_for ADMISSION_LEASE_HELD
FIESTA_TEST_PORT="$port" node "$repo/tests/e2e/client/admission.js" "$root/held" HELD
grep -Fxq HELD "$root/held"
touch "$root/release"
wait_for ADMISSION_LEASE_RELEASED
FIESTA_TEST_PORT="$port" node "$repo/tests/e2e/client/admission.js" "$root/joined" JOINED
grep -Fxq JOINED "$root/joined"
wait_for ADMISSION_ONLINE_PLAYER_BLOCKED_LEASE
echo 'Player admission blocked during lease and succeeded after release'
