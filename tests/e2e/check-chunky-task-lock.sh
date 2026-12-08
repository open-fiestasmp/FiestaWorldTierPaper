#!/usr/bin/env bash
set -euo pipefail

: "${SERVER_JAR:?set SERVER_JAR to the patched Paper bundler JAR}"
: "${PLUGIN_JAR:?set PLUGIN_JAR to tests/e2e/build/FiestaTierE2E.jar}"
: "${CHUNKY_JAR:?set CHUNKY_JAR to the FiestaChunky Bukkit plugin JAR}"

for file in "$SERVER_JAR" "$PLUGIN_JAR" "$CHUNKY_JAR"; do
  [[ "$file" = /* && -f "$file" && ! -L "$file" ]] || {
    echo "test JAR must be an absolute regular file: $file" >&2
    exit 2
  }
done

server_jar=$(realpath -e -- "$SERVER_JAR")
plugin_jar=$(realpath -e -- "$PLUGIN_JAR")
chunky_jar=$(realpath -e -- "$CHUNKY_JAR")
root=$(mktemp -d /tmp/fiesta-chunky-lock-paper-XXXXXX)
server_dir="$root/server"
server_pid=
result_file="$root/result.log"
hold_file="$root/guard/state"

cleanup() {
  local status=$?
  trap - EXIT HUP INT TERM
  if [[ -n "$server_pid" ]] && kill -0 "$server_pid" 2>/dev/null; then
    kill -TERM -- "-$server_pid" 2>/dev/null || true
    wait "$server_pid" 2>/dev/null || true
  fi
  if [[ "$status" -eq 0 ]]; then
    rm -rf -- "$root"
  else
    echo "test files kept in $root" >&2
  fi
  exit "$status"
}
trap cleanup EXIT HUP INT TERM

mkdir -p "$server_dir/plugins/Chunky" "$(dirname "$hold_file")"
cp -- "$server_jar" "$server_dir/server.jar"
cp -- "$plugin_jar" "$server_dir/plugins/FiestaTierE2E.jar"
cp -- "$chunky_jar" "$server_dir/plugins/Chunky.jar"
cat > "$server_dir/plugins/Chunky/config.yml" <<EOF
version: 2
language: en
continue-on-restart: false
force-load-existing-chunks: false
silent: true
update-interval: 15
task-admission-hold-file: $hold_file
EOF
printf '%s\n' target > "$hold_file"
cat > "$server_dir/eula.txt" <<'EOF'
eula=true
EOF
cat > "$server_dir/server.properties" <<'EOF'
server-ip=127.0.0.1
server-port=0
online-mode=false
level-name=world
level-seed=20261204
level-type=minecraft:normal
gamemode=survival
difficulty=peaceful
spawn-protection=0
view-distance=3
simulation-distance=3
max-players=1
allow-flight=true
enable-query=false
enable-rcon=false
EOF

(cd "$server_dir" && exec setsid timeout --kill-after=5s 120s nice -n 19 java \
  -XX:ActiveProcessorCount=2 -Xms512M -Xmx1G \
  -Dfiesta.test.mode=chunky-lock \
  -Dfiesta.test.chunkyHold="$hold_file" \
  -Dfiesta.test.result="$result_file" \
  -jar server.jar nogui) > "$root/server.log" 2>&1 &
server_pid=$!

admission_released=0
for _ in $(seq 1 600); do
  if grep -Fq 'CHUNKY_ADMISSION_BLOCKED' "$result_file" 2>/dev/null \
      && [[ "$admission_released" -eq 0 ]]; then
    python3 - "$hold_file" <<'PY'
import fcntl
import sys
from pathlib import Path

state = Path(sys.argv[1])
with state.with_suffix(state.suffix + ".lock").open("a+b") as lock:
    fcntl.lockf(lock, fcntl.LOCK_EX)
    state.unlink()
PY
    admission_released=1
  fi
  if grep -Fq 'CHUNKY_ADMISSION_BLOCKED_AND_RELEASED_AFTER_CANCEL' "$result_file" 2>/dev/null; then
    break
  fi
  if grep -Fq 'FAILED:' "$result_file" 2>/dev/null; then
    cat "$root/server.log" "$result_file" >&2
    exit 1
  fi
  if ! kill -0 "$server_pid" 2>/dev/null; then
    cat "$root/server.log" "$result_file" >&2
    echo "Paper exited before the Chunky task-lock probe completed" >&2
    exit 1
  fi
  sleep 0.2
done

grep -Fq 'CHUNKY_ADMISSION_BLOCKED_AND_RELEASED_AFTER_CANCEL' "$result_file" || {
  cat "$root/server.log" "$result_file" >&2
  echo "Chunky task-lock probe did not complete before timeout" >&2
  exit 1
}
set +e
wait "$server_pid"
server_status=$?
set -e
server_pid=
if [[ "$server_status" -ne 0 ]]; then
  cat "$root/server.log" "$result_file" >&2
  exit "$server_status"
fi
echo "Paper and Chunky honored the shared admission hold, then released task admission safely after cancellation."
