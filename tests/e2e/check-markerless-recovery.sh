#!/usr/bin/env bash
set -Eeuo pipefail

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
repo_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
root=$(mktemp -d /tmp/fiesta-markerless-paper-XXXXXX)
server_dir="$root/server"
server_pid=
client_pid=
failure_line=
failure_command=
keep_root=${FIESTA_TEST_KEEP_ROOT:-0}
rich=${FIESTA_TEST_RICH:-0}
case "$keep_root" in 0|1) ;; *) echo "FIESTA_TEST_KEEP_ROOT must be 0 or 1" >&2; exit 2 ;; esac
case "$rich" in 0|1) ;; *) echo "FIESTA_TEST_RICH must be 0 or 1" >&2; exit 2 ;; esac
client_mode=${FIESTA_TEST_CLIENT:-0}
case "$client_mode" in 0|1) ;; *) echo "FIESTA_TEST_CLIENT must be 0 or 1" >&2; exit 2 ;; esac
client_port=${FIESTA_TEST_PORT:-25671}
case "$client_port" in ''|*[!0-9]*) echo "FIESTA_TEST_PORT must be a TCP port number" >&2; exit 2 ;; esac
client_port=$((10#$client_port))
if (( client_port < 1024 || client_port > 65535 )); then
  echo "FIESTA_TEST_PORT must be between 1024 and 65535" >&2
  exit 2
fi
crash_restart=${FIESTA_TEST_CRASH_RESTART:-0}
case "$crash_restart" in 0|1) ;; *) echo "FIESTA_TEST_CRASH_RESTART must be 0 or 1" >&2; exit 2 ;; esac
failure_exit_code=${FIESTA_TEST_FAILURE_EXIT_CODE:-75}
case "$failure_exit_code" in 1|28|75) ;; *) echo "FIESTA_TEST_FAILURE_EXIT_CODE must be 1, 28, or 75" >&2; exit 2 ;; esac
partial_restore=${FIESTA_TEST_PARTIAL_RESTORE_ON_FAILURE:-0}
case "$partial_restore" in 0|1) ;; *) echo "FIESTA_TEST_PARTIAL_RESTORE_ON_FAILURE must be 0 or 1" >&2; exit 2 ;; esac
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
restore_timeout_seconds=${FIESTA_TEST_RESTORE_TIMEOUT_SECONDS:-60}
case "$restore_timeout_seconds" in
  ''|*[!0-9]*) echo "FIESTA_TEST_RESTORE_TIMEOUT_SECONDS must be an integer from 1 to 7200" >&2; exit 2 ;;
  *)
    restore_timeout_seconds=$((10#$restore_timeout_seconds))
    if (( restore_timeout_seconds < 1 || restore_timeout_seconds > 7200 )); then
      echo "FIESTA_TEST_RESTORE_TIMEOUT_SECONDS must be an integer from 1 to 7200" >&2
      exit 2
    fi
    ;;
esac
restore_delay_seconds=${FIESTA_TEST_RESTORE_DELAY_SECONDS:-0}
case "$restore_delay_seconds" in
  ''|*[!0-9]*) echo "FIESTA_TEST_RESTORE_DELAY_SECONDS must be 0 or an integer from 1 to 120" >&2; exit 2 ;;
  *)
    restore_delay_seconds=$((10#$restore_delay_seconds))
    if (( restore_delay_seconds > 120 )); then
      echo "FIESTA_TEST_RESTORE_DELAY_SECONDS must be 0 or an integer from 1 to 120" >&2
      exit 2
    fi
    ;;
esac
if (( restore_delay_seconds > 0 && restore_delay_seconds <= restore_timeout_seconds )); then
  echo "FIESTA_TEST_RESTORE_DELAY_SECONDS must exceed FIESTA_TEST_RESTORE_TIMEOUT_SECONDS" >&2
  exit 2
fi
if [[ "$crash_restart" == 1 && "$rich" != 1 ]]; then
  echo "FIESTA_TEST_CRASH_RESTART requires FIESTA_TEST_RICH=1" >&2
  exit 2
fi
if [[ "$crash_restart" == 1 && "$permanent_window" != 0 ]]; then
  echo "FIESTA_TEST_PERMANENT_WINDOW_SECONDS cannot be combined with FIESTA_TEST_CRASH_RESTART" >&2
  exit 2
fi
if [[ "$partial_restore" == 1 && ( "$failure_exit_code" != 28 || "$rich" == 1 || "$crash_restart" == 1 || "$restore_delay_seconds" != 0 ) ]]; then
  echo "partial restore mode requires exit code 28 without rich data, crash restart, or restore delay" >&2
  exit 2
fi
if [[ "$client_mode" == 1 && "$crash_restart" == 1 ]]; then
  echo "FIESTA_TEST_CLIENT cannot be combined with FIESTA_TEST_CRASH_RESTART" >&2
  exit 2
fi
if [[ "$client_mode" == 1 && ( ! -f "$repo_root/tests/e2e/client/probe.js" || ! -d "$repo_root/tests/e2e/client/node_modules/minecraft-protocol" ) ]]; then
  echo "FIESTA_TEST_CLIENT requires the tests/e2e/client dependencies" >&2
  exit 2
fi
cleanup() {
  local status=$?
  trap - EXIT HUP INT TERM
  if [[ "$status" -ne 0 ]]; then
    printf 'test failed at line %s: %s\n' "${failure_line:-unknown}" "${failure_command:-unknown}" >&2
    for log in "$root/seed-server.log" "$root/outage-server.log" "$root/client-process.log" "$root/client-results.log"; do
      if [[ -s "$log" ]]; then
        printf '\n--- %s ---\n' "${log##*/}" >&2
        tail -n 80 "$log" >&2
      fi
    done
    if [[ -f "$root/attempts" ]]; then
      printf '\nrestore attempts: %s\n' "$(wc -l < "$root/attempts")" >&2
    fi
    if [[ -f "$root/state" ]]; then
      printf 'journal state: %s\n' "$(cat "$root/state")" >&2
    fi
  fi
  if [[ -n "$client_pid" ]] && kill -0 "$client_pid" 2>/dev/null; then
    kill -TERM "$client_pid" 2>/dev/null || true
    wait "$client_pid" 2>/dev/null || true
  fi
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
trap 'failure_line=$LINENO; failure_command=$BASH_COMMAND' ERR
trap cleanup EXIT HUP INT TERM

mkdir -p "$server_dir/plugins" "$root/remote"
cp -- "$server_jar" "$server_dir/server.jar"
cp -- "$plugin_jar" "$server_dir/plugins/FiestaTierE2E.jar"
server_port=0
if [[ "$client_mode" == 1 ]]; then
  server_port=$client_port
fi
cat > "$server_dir/eula.txt" <<'EOF'
eula=true
EOF
cat > "$server_dir/server.properties" <<EOF
server-ip=127.0.0.1
server-port=$server_port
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
if [[ "$partial_restore" == 1 ]]; then
  test "$(stat -c %s "$server_dir/world/region/r.10.10.mca")" -gt 64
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
printf '%s\n' "$restore_delay_seconds" > "$root/restore-delay-seconds"
printf '%s\n' "$failure_exit_code" > "$root/failure-exit-code"
printf '%s\n' "$partial_restore" > "$root/partial-restore"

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
      if [ -e "$root/check-timeout-children" ]; then
        exit "$(cat "$root/failure-exit-code")"
      fi
      delay=$(cat "$root/restore-delay-seconds")
      if [ "$delay" -gt 0 ]; then
        sleep "$delay" &
        child=$!
        child_start=$(awk '{print $22}' "/proc/$child/stat")
        printf '%s %s\n' "$child" "$child_start" >> "$root/restore-child-pids"
        wait "$child"
      fi
      if [ "$(cat "$root/partial-restore")" = 1 ]; then
        mkdir -p "$dimension_root/region"
        head -c 64 "$root/remote/region/r.10.10.mca" > "$dimension_root/region/r.10.10.mca"
      fi
      exit "$(cat "$root/failure-exit-code")"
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
    for member in $members; do
      cmp -s "$root/remote/$member" "$dimension_root/$member" || exit 74
    done
    : > "$root/restored-bundle-matched"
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
  local client_receipt_args=()
  if [[ "$client_mode" == 1 ]]; then
    client_receipt_args+=("-Dfiesta.test.clientTargetReceived=$root/client-target-received")
  fi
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
    -Dfiesta.worldTier.restoreTimeoutSeconds="$restore_timeout_seconds" \
    "${client_receipt_args[@]}" \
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
  if [[ "$partial_restore" == 0 ]]; then
    for member in "${bundle_members[@]}"; do
      test ! -e "$server_dir/world/$member"
    done
    test ! -e "$marker"
    test "$(cat "$root/state")" = REMOTE
  fi
}

assert_restore_pending() {
  local member local_path
  for member in "${bundle_members[@]}"; do
    local_path="$server_dir/world/$member"
    if [[ "$partial_restore" == 1 && "$member" == region/r.10.10.mca ]]; then
      test -s "$local_path"
      test "$(stat -c %s "$local_path")" -eq 64
      cmp -n 64 "$root/remote/$member" "$local_path"
      if cmp -s "$root/remote/$member" "$local_path"; then
        echo "partial region unexpectedly matches the remote source before recovery" >&2
        exit 1
      fi
    else
      test ! -e "$local_path"
    fi
  done
  test ! -e "$marker"
  test "$(cat "$root/state")" = REMOTE
}

start_outage_server "$root/outage-server.log"
wait_for_outage_gate "$root/outage-server.log"

if [[ "$client_mode" == 1 ]]; then
  (
    cd "$repo_root/tests/e2e/client"
    FIESTA_TEST_HOST=127.0.0.1 \
      FIESTA_TEST_PORT="$client_port" \
      FIESTA_TEST_USERNAME="TierProbe$RANDOM" \
      FIESTA_TEST_TARGET_RECEIVED_PATH="$root/client-target-received" \
      node probe.js "$root/client-ready" "$root/client-results.log"
  ) > "$root/client-process.log" 2>&1 &
  client_pid=$!
  for _ in $(seq 1 150); do
    [[ -f "$root/client-ready" ]] && break
    if ! kill -0 "$client_pid" 2>/dev/null; then
      cat "$root/client-process.log" >&2
      echo "loopback client exited before login" >&2
      exit 1
    fi
    sleep 0.2
  done
  test -f "$root/client-ready"
fi

for _ in $(seq 1 150); do
  attempts=$(wc -l < "$root/attempts")
  [[ "$attempts" -ge 2 ]] && break
  if ! kill -0 "$server_pid" 2>/dev/null; then
    echo "Paper exited while markerless restore was unavailable" >&2
    exit 1
  fi
  if [[ "$partial_restore" == 0 ]]; then
    for member in "${bundle_members[@]}"; do
      test ! -e "$server_dir/world/$member"
    done
    test ! -e "$marker"
  fi
  sleep 0.2
done
attempts=$(wc -l < "$root/attempts")
test "$attempts" -ge 2
assert_restore_pending
if [[ "$client_mode" == 1 ]] && ! kill -0 "$client_pid" 2>/dev/null; then
  cat "$root/client-process.log" "$root/client-results.log" >&2
  echo "loopback client disconnected while the marked chunk was unavailable" >&2
  exit 1
fi
if [[ "$client_mode" == 1 ]] && grep -Eq 'TARGET_CHUNK_PACKET:.*:320,320' "$root/client-results.log"; then
  echo "loopback client received the target chunk before the restore was allowed" >&2
  exit 1
fi
if (( permanent_window > 0 )); then
  attempts_before_window=$(wc -l < "$root/attempts")
  end=$((SECONDS + permanent_window))
  while (( SECONDS < end )); do
    if ! kill -0 "$server_pid" 2>/dev/null; then
      echo "Paper exited while the restore kept failing" >&2
      exit 1
    fi
    assert_restore_pending
    sleep 0.2
  done
  attempts=$(wc -l < "$root/attempts")
  window_attempts=$((attempts - attempts_before_window))
  if [[ "$window_attempts" -lt 3 || "$window_attempts" -gt 8 ]]; then
    echo "expected 3 to 8 backoff-limited attempts during the permanent failure window, found $window_attempts" >&2
    exit 1
  fi
  grep -Fq 'OUTAGE_SERVER_ALIVE_AND_LOCAL_CHUNK_LOADED' "$root/outage-result.log"
  grep -Fq 'retrying in' "$root/outage-server.log"
  if (( restore_delay_seconds > restore_timeout_seconds )); then
    # Stop spawning new children while checking that timed-out ones have exited.
    touch "$root/check-timeout-children"
    sleep "$((restore_timeout_seconds + 1))"
    if [[ -f "$root/restore-child-pids" ]]; then
      while read -r child child_start; do
        if [[ -r "/proc/$child/stat" ]]; then
          current_start=$(awk '{print $22}' "/proc/$child/stat")
          if [[ "$current_start" == "$child_start" ]]; then
            child_state=$(ps -o stat= -p "$child" 2>/dev/null | tr -d ' ' || true)
            case "$child_state" in
              ''|Z*) ;;
              *)
                echo "timed-out restore helper child $child is still running: $(ps -o stat=,cmd= -p "$child" 2>/dev/null)" >&2
                exit 1
                ;;
            esac
          fi
        fi
      done < "$root/restore-child-pids"
    fi
  fi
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
assert_restore_pending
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
test -f "$root/restored-bundle-matched"
test ! -e "$marker"
test "$(cat "$root/state")" = LOCAL

if [[ "$client_mode" == 1 ]]; then
  set +e
  wait "$client_pid"
  client_status=$?
  set -e
  client_pid=
  if [[ "$client_status" -ne 0 ]] || ! grep -Eq 'TARGET_CHUNK_PACKET:.*:320,320' "$root/client-results.log"; then
    cat "$root/client-process.log" "$root/client-results.log" >&2
    echo "loopback client did not receive the restored target chunk" >&2
    exit 1
  fi
  test -s "$root/client-target-received"
  grep -Fq 'CLIENT_RECEIVED_TARGET_CHUNK' "$root/outage-result.log"
  if grep -Fq 'CLIENT_TIMEOUT_WAITING_FOR_TARGET_CHUNK' "$root/client-results.log"; then
    echo "loopback client timed out before receiving the restored target chunk" >&2
    exit 1
  fi
  printf 'Loopback client received the restored target chunk: %s\n' \
    "$(grep -E 'TARGET_CHUNK_PACKET:.*:320,320' "$root/client-results.log" | tail -1)"
fi

if [[ "$crash_restart" == 1 ]]; then
  printf 'Paper crash and restart recovered the complete rich region (%s attempts before crash, %s total).\n' \
    "$attempts" "$attempts_after_restart"
fi

if [[ "$partial_restore" == 1 ]]; then
  printf 'Disk-full retry kept the partial region unavailable; the loopback client received the chunk only after a byte-matched restore.\n'
elif (( permanent_window > 0 )); then
  printf 'Permanent restore failure stayed pending for %s seconds after %s retries during the window, then recovered.\n' \
    "$permanent_window" "$window_attempts"
elif [[ "$rich" == 1 ]]; then
  printf 'Full-data markerless recovery passed after %s failed attempts.\n' "$attempts"
else
  printf 'Markerless recovery passed after %s failed attempts; Paper stayed up and loaded the saved block.\n' "$attempts"
fi
