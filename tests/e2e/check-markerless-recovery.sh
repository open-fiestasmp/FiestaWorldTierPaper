#!/usr/bin/env bash
set -euo pipefail

: "${SERVER_JAR:?set SERVER_JAR to the patched Paper bundler JAR}"
: "${PLUGIN_JAR:?set PLUGIN_JAR to tests/e2e/build/FiestaTierE2E.jar}"

for file in "$SERVER_JAR" "$PLUGIN_JAR"; do
  [[ "$file" = /* && -f "$file" && ! -L "$file" ]] || {
    echo "test JAR must be an absolute regular file: $file" >&2
    exit 2
  }
done

server_jar=$(realpath -e -- "$SERVER_JAR")
plugin_jar=$(realpath -e -- "$PLUGIN_JAR")
root=$(mktemp -d /tmp/fiesta-markerless-paper-XXXXXX)
server_dir="$root/server"
server_pid=
keep_root=${FIESTA_TEST_KEEP_ROOT:-0}
rich=${FIESTA_TEST_RICH:-0}
case "$keep_root" in 0|1) ;; *) echo "FIESTA_TEST_KEEP_ROOT must be 0 or 1" >&2; exit 2 ;; esac
case "$rich" in 0|1) ;; *) echo "FIESTA_TEST_RICH must be 0 or 1" >&2; exit 2 ;; esac
crash_restart=${FIESTA_TEST_CRASH_RESTART:-0}
case "$crash_restart" in 0|1) ;; *) echo "FIESTA_TEST_CRASH_RESTART must be 0 or 1" >&2; exit 2 ;; esac
failure_exit_code=${FIESTA_TEST_FAILURE_EXIT_CODE:-75}
case "$failure_exit_code" in 1|75) ;; *) echo "FIESTA_TEST_FAILURE_EXIT_CODE must be 1 or 75" >&2; exit 2 ;; esac
permanent_window=${FIESTA_TEST_PERMANENT_WINDOW_SECONDS:-0}
case "$permanent_window" in
  0) ;;
  ''|*[!0-9]*) echo "FIESTA_TEST_PERMANENT_WINDOW_SECONDS must be 0 or an integer from 15 to 45" >&2; exit 2 ;;
  *)
    permanent_window=$((10#$permanent_window))
    if (( permanent_window < 15 || permanent_window > 45 )); then
      echo "FIESTA_TEST_PERMANENT_WINDOW_SECONDS must be 0 or an integer from 15 to 45" >&2
      exit 2
    fi
    ;;
esac
if [[ "$crash_restart" == 1 && "$rich" != 1 ]]; then
  echo "FIESTA_TEST_CRASH_RESTART requires FIESTA_TEST_RICH=1" >&2
  exit 2
fi
if [[ "$crash_restart" == 1 && "$permanent_window" != 0 ]]; then
  echo "FIESTA_TEST_PERMANENT_WINDOW_SECONDS cannot be combined with FIESTA_TEST_CRASH_RESTART" >&2
  exit 2
fi
export FIESTA_TEST_FAILURE_EXIT_CODE="$failure_exit_code"

cleanup() {
  local status=$?
  trap - EXIT HUP INT TERM
  if [[ -n "$server_pid" ]] && kill -0 "$server_pid" 2>/dev/null; then
    kill -TERM -- "-$server_pid" 2>/dev/null || true
    wait "$server_pid" 2>/dev/null || true
  fi
  if [[ "$status" -eq 0 && "$keep_root" == 0 ]]; then
    rm -rf -- "$root"
  else
    echo "test files kept in $root" >&2
  fi
  exit "$status"
}
trap cleanup EXIT HUP INT TERM

mkdir -p "$server_dir/plugins" "$root/remote"
cp -- "$server_jar" "$server_dir/server.jar"
cp -- "$plugin_jar" "$server_dir/plugins/FiestaTierE2E.jar"
cat > "$server_dir/eula.txt" <<'EOF'
eula=true
EOF
cat > "$server_dir/server.properties" <<'EOF'
server-ip=127.0.0.1
server-port=0
online-mode=false
level-name=world
level-seed=20261125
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

run_seed() {
  local mode=$1
  (cd "$server_dir" && timeout --kill-after=5s 180s nice -n 19 java \
    -XX:ActiveProcessorCount=2 -Xms512M -Xmx1G \
    -Dfiesta.test.mode="$mode" \
    -Dfiesta.test.chunkX=320 -Dfiesta.test.chunkZ=320 \
    -Dfiesta.test.result="$root/seed-result.log" \
    -Dfiesta.test.keepAliveSeconds=0 \
    -jar server.jar nogui) > "$root/seed-server.log" 2>&1
}

run_seed seed
grep -Eq 'FIESTA_TIER_E2E_SEEDED:[0-9]+ms' "$root/seed-server.log"
if [[ "$rich" == 1 ]]; then
  run_seed seed-rich
  grep -Eq 'FIESTA_TIER_E2E_SEEDED_FULL_DATA:[0-9]+ms' "$root/seed-server.log"
fi
terrain="$server_dir/world/region/r.10.10.mca"
marker="$server_dir/world/.world-tier/remote/r.10.10.json"
test -s "$terrain"
test ! -e "$marker"
if [[ "$rich" == 1 ]]; then
  bundle_members=(region/r.10.10.mca entities/r.10.10.mca poi/r.10.10.mca region/c.320.320.mcc)
  test "$(stat -c %s "$server_dir/world/region/c.320.320.mcc")" -gt 1048576
  touch "$root/rich"
else
  bundle_members=(region/r.10.10.mca)
fi
for member in "${bundle_members[@]}"; do
  test -s "$server_dir/world/$member"
  mkdir -p "$root/remote/$(dirname -- "$member")"
  cp -- "$server_dir/world/$member" "$root/remote/$member"
  rm -- "$server_dir/world/$member"
done
printf 'REMOTE\n' > "$root/state"
printf '{}\n' > "$root/tier-test-config.json"
chmod 600 "$root/tier-test-config.json"
: > "$root/attempts"

cat > "$root/restore-command.sh" <<'EOF'
#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
operation=$1
shift
dimension_root=
region_x=
region_z=
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dimension-root) dimension_root=$2; shift 2 ;;
    --region-x) region_x=$2; shift 2 ;;
    --region-z) region_z=$2; shift 2 ;;
    *) shift ;;
  esac
done
if [ "$dimension_root" != "$root/server/world" ]; then
  exit 2
fi
case "$operation" in
  region-state)
    if [ "$region_x" = 10 ] && [ "$region_z" = 10 ]; then
      cat "$root/state"
    else
      printf 'UNTRACKED\n'
    fi
    ;;
  recover-region)
    printf 'recover-region %s %s\n' "$region_x" "$region_z" >> "$root/attempts"
    if [ ! -e "$root/allow-restore" ]; then
      exit "${FIESTA_TEST_FAILURE_EXIT_CODE:-75}"
    fi
    if [ "$region_x" != 10 ] || [ "$region_z" != 10 ] || [ "$(cat "$root/state")" != REMOTE ]; then
      exit 2
    fi
    if [ -e "$root/rich" ]; then
      members='region/r.10.10.mca entities/r.10.10.mca poi/r.10.10.mca region/c.320.320.mcc'
    else
      members='region/r.10.10.mca'
    fi
    for member in $members; do
      mkdir -p "$dimension_root/$(dirname -- "$member")"
      cp -- "$root/remote/$member" "$dimension_root/$member"
    done
    printf 'LOCAL\n' > "$root/state"
    printf 'LOCAL\n'
    ;;
  *)
    exit 2
    ;;
esac
EOF
chmod 700 "$root/restore-command.sh"

outage_mode=outage
if [[ "$rich" == 1 ]]; then
  outage_mode=outage-rich
fi

start_outage_server() {
  local server_log=$1
  (cd "$server_dir" && exec setsid timeout --kill-after=5s 150s nice -n 19 java \
    -XX:ActiveProcessorCount=2 -Xms512M -Xmx1G \
    -Dfiesta.test.mode="$outage_mode" \
    -Dfiesta.test.chunkX=320 -Dfiesta.test.chunkZ=320 \
    -Dfiesta.test.localChunkX=128 -Dfiesta.test.localChunkZ=128 \
    -Dfiesta.test.result="$root/outage-result.log" \
    -Dfiesta.test.restoreAvailable="$root/outage-ready" \
    -Dfiesta.test.outageMillis=5000 \
    -Dfiesta.worldTier.command="$root/restore-command.sh" \
    -Dfiesta.worldTier.config="$root/tier-test-config.json" \
    -Dfiesta.worldTier.journalLookupEnabled=true \
    -Dfiesta.worldTier.restoreTimeoutSeconds=60 \
    -jar server.jar nogui) > "$server_log" 2>&1 &
  server_pid=$!
}

wait_for_outage_gate() {
  local server_log=$1
  for _ in $(seq 1 450); do
    [[ -f "$root/outage-ready" ]] && break
    if ! kill -0 "$server_pid" 2>/dev/null; then
      echo "Paper exited before the outage gate; see $server_log" >&2
      exit 1
    fi
    sleep 0.2
  done
  test -f "$root/outage-ready"
  for member in "${bundle_members[@]}"; do
    test ! -e "$server_dir/world/$member"
  done
  test ! -e "$marker"
  test "$(cat "$root/state")" = REMOTE
}

start_outage_server "$root/outage-server.log"
wait_for_outage_gate "$root/outage-server.log"

for _ in $(seq 1 150); do
  attempts=$(wc -l < "$root/attempts")
  [[ "$attempts" -ge 2 ]] && break
  if ! kill -0 "$server_pid" 2>/dev/null; then
    echo "Paper exited while markerless restore was unavailable" >&2
    exit 1
  fi
  for member in "${bundle_members[@]}"; do
    test ! -e "$server_dir/world/$member"
  done
  test ! -e "$marker"
  sleep 0.2
done
attempts=$(wc -l < "$root/attempts")
test "$attempts" -ge 2
if (( permanent_window > 0 )); then
  end=$((SECONDS + permanent_window))
  while (( SECONDS < end )); do
    if ! kill -0 "$server_pid" 2>/dev/null; then
      echo "Paper exited while the restore kept failing" >&2
      exit 1
    fi
    for member in "${bundle_members[@]}"; do
      test ! -e "$server_dir/world/$member"
    done
    test ! -e "$marker"
    test "$(cat "$root/state")" = REMOTE
    sleep 0.2
  done
  attempts=$(wc -l < "$root/attempts")
  if [[ "$attempts" -lt 3 || "$attempts" -gt 8 ]]; then
    echo "expected 3 to 8 backoff-limited attempts during the permanent failure, found $attempts" >&2
    exit 1
  fi
  grep -Fq 'OUTAGE_SERVER_ALIVE_AND_LOCAL_CHUNK_LOADED' "$root/outage-result.log"
  grep -Fq 'retrying in' "$root/outage-server.log"
fi
if [[ "$crash_restart" == 1 ]]; then
  if [[ "$attempts" -gt 6 ]]; then
    echo "too many restore attempts before simulated crash: $attempts" >&2
    exit 1
  fi
  kill -KILL -- "-$server_pid"
  set +e
  wait "$server_pid"
  crash_status=$?
  set -e
  server_pid=
  test "$crash_status" -eq 137
  for member in "${bundle_members[@]}"; do
    test ! -e "$server_dir/world/$member"
  done
  test ! -e "$marker"
  test "$(cat "$root/state")" = REMOTE
  rm -- "$root/outage-ready"

  start_outage_server "$root/outage-server-restart.log"
  wait_for_outage_gate "$root/outage-server-restart.log"
  for _ in $(seq 1 150); do
    attempts_after_restart=$(wc -l < "$root/attempts")
    [[ "$attempts_after_restart" -gt "$attempts" ]] && break
    if ! kill -0 "$server_pid" 2>/dev/null; then
      echo "Paper exited before retrying the restore after restart" >&2
      exit 1
    fi
    sleep 0.2
  done
  attempts_after_restart=$(wc -l < "$root/attempts")
  if [[ "$attempts_after_restart" -le "$attempts" ]]; then
    echo "the restore helper was not retried after Paper restarted" >&2
    exit 1
  fi
  if [[ "$((attempts_after_restart - attempts))" -gt 6 ]]; then
    echo "too many restore attempts after restart: $((attempts_after_restart - attempts))" >&2
    exit 1
  fi
fi
for member in "${bundle_members[@]}"; do
  test ! -e "$server_dir/world/$member"
done
test ! -e "$marker"
test "$(cat "$root/state")" = REMOTE
touch "$root/allow-restore"

set +e
wait "$server_pid"
result=$?
set -e
server_pid=
test "$result" -eq 0
grep -Fq 'OUTAGE_SERVER_ALIVE_AND_LOCAL_CHUNK_LOADED' "$root/outage-result.log"
if [[ "$rich" == 1 ]]; then
  grep -Eq 'OUTAGE_FULL_DATA_RECOVERED:[0-9]+ms' "$root/outage-result.log"
else
  grep -Eq 'OUTAGE_RECOVERED:[0-9]+ms' "$root/outage-result.log"
fi
for member in "${bundle_members[@]}"; do
  test -s "$server_dir/world/$member"
done
test ! -e "$marker"
test "$(cat "$root/state")" = LOCAL

if [[ "$crash_restart" == 1 ]]; then
  printf 'Paper crash and restart recovered the complete rich region (%s attempts before crash, %s total).\n' \
    "$attempts" "$attempts_after_restart"
fi

if (( permanent_window > 0 )); then
  printf 'Permanent restore failure stayed pending for %s seconds after %s failed attempts, then recovered.\n' \
    "$permanent_window" "$attempts"
elif [[ "$rich" == 1 ]]; then
  printf 'Full-data markerless recovery passed after %s failed attempts.\n' "$attempts"
else
  printf 'Markerless recovery passed after %s failed attempts; Paper stayed up and loaded the saved block.\n' "$attempts"
fi
