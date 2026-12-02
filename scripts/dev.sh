#!/usr/bin/env bash
#
# Local dev servers: brain (the distribution jar) and face (vite).
#
#   scripts/dev.sh build                   Maven install + web packages
#   scripts/dev.sh start|stop|restart      both servers
#   scripts/dev.sh status                  both servers
#   scripts/dev.sh brain start|stop|restart|status|log [lines]
#   scripts/dev.sh face  start|stop|restart|status|log [lines]
#
# Needs a MongoDB on localhost:27017 (default login root/example).
#
# Local settings are in confidential/dev.env (not committed), created on the
# first start: ports, database, data directory, encryption password and whether
# the Acme demo tenant is seeded. With the demo tenant the brain also reads
# confidential/init-settings.yaml (LLM keys), looked up from this folder
# upwards. For an own tenant set VANCE_BOOTSTRAP_FILE there instead, see
# bootstrap.example.yaml.
#
# The brain listens on 127.0.0.1 only. It runs from a copy of the jar, so a
# build does not disturb it; restart to pick the build up.
set -euo pipefail
cd "$(dirname "$0")/.."
root="$(pwd)"
env_file="$root/confidential/dev.env"
face_dir="$root/client/packages/vance-face"

create_env() {
    [ -f "$env_file" ] && return 0
    mkdir -p "$root/confidential"
    (
        umask 077
        cat >"$env_file" <<EOF
# Local settings of scripts/dev.sh. Not committed.
DEV_BRAIN_PORT=9971
DEV_FACE_PORT=9961
VANCE_ENCRYPTION_PASSWORD=$(openssl rand -hex 24)
VANCE_BOOTSTRAP_ACME=true
SPRING_MONGODB_URI=mongodb://root:example@localhost:27017/vancepire?authSource=admin
SPRING_MONGODB_DATABASE=vancepire
VANCE_DIR=$HOME/.vancepire
VANCE_HOMES_ROOT=$HOME/.vancepire/homes
VANCE_SCRIPT_LIBRARIES_ROOT=$HOME/.vancepire/script-libraries
EOF
    )
    echo "Created $env_file"
}

load_env() {
    create_env
    set -a
    # shellcheck disable=SC1090
    . "$env_file"
    set +a
    brain_port="${DEV_BRAIN_PORT:-9971}"
    face_port="${DEV_FACE_PORT:-9961}"
    run_dir="${VANCE_DIR:-$HOME/.vancepire}/dev"
    brain_jar="$run_dir/brain.jar"
    brain_log="$run_dir/brain.log"
    face_log="$run_dir/face.log"
    mkdir -p "$run_dir"
}

listening() {
    lsof -nP -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1
}

brain_pids() {
    pgrep -f -- "-jar $brain_jar" || true
}

face_pids() {
    pgrep -f -- "vite(\.js)? --port $face_port" || true
}

# wait_port <port> <seconds> <pids function>: fails when the process ends first.
wait_port() {
    local waited=0
    while [ "$waited" -lt "$2" ]; do
        listening "$1" && return 0
        sleep 1
        waited=$((waited + 1))
        [ "$waited" -gt 3 ] && [ -z "$("$3")" ] && return 1
    done
    return 1
}

stop_pids() {
    local label="$1" pids_of="$2" pids waited=0
    pids="$("$pids_of")"
    if [ -z "$pids" ]; then
        echo "$label is not running."
        return 0
    fi
    # shellcheck disable=SC2086
    kill $pids 2>/dev/null || true
    while [ -n "$("$pids_of")" ]; do
        if [ "$waited" -ge 30 ]; then
            # shellcheck disable=SC2046
            kill -9 $("$pids_of") 2>/dev/null || true
            echo "$label killed after 30 s."
            return 0
        fi
        sleep 1
        waited=$((waited + 1))
    done
    echo "$label stopped."
}

brain() {
    case "${1:-status}" in
        start)
            if [ -n "$(brain_pids)" ]; then
                echo "Brain is already running."
                return 0
            fi
            if listening "$brain_port"; then
                echo "Port $brain_port is taken by another process." >&2
                return 1
            fi
            if ! listening 27017; then
                echo "No MongoDB on localhost:27017." >&2
                return 1
            fi
            local jar
            jar="$(ls "$root"/server/vancepire-distribution/target/vancepire-distribution-*-exec.jar 2>/dev/null | head -1 || true)"
            if [ -z "$jar" ]; then
                echo "The brain is not built - run scripts/dev.sh build." >&2
                return 1
            fi
            cp "$jar" "$brain_jar"
            [ -f "$brain_log" ] && mv "$brain_log" "${brain_log%.log}.prev.log"
            echo "Starting brain on port $brain_port (log $brain_log)"
            SERVER_PORT="$brain_port" SERVER_ADDRESS=127.0.0.1 \
                VANCE_WEB_PUBLICBASEURL="${VANCE_WEB_PUBLICBASEURL:-http://localhost:$face_port}" \
                nohup java --enable-native-access=ALL-UNNAMED -jar "$brain_jar" >"$brain_log" 2>&1 &
            if wait_port "$brain_port" 180 brain_pids; then
                echo "Brain is up."
            else
                echo "Brain did not come up - see $brain_log" >&2
                grep -E "APPLICATION FAILED|Caused by| ERROR " "$brain_log" | tail -5 >&2 || true
                return 1
            fi
            ;;
        stop) stop_pids "Brain" brain_pids ;;
        restart)
            brain stop
            brain start
            ;;
        status)
            if [ -z "$(brain_pids)" ]; then
                echo "Brain: stopped"
            elif listening "$brain_port"; then
                echo "Brain: running on port $brain_port, log $brain_log"
            else
                echo "Brain: starting, log $brain_log"
            fi
            ;;
        log) tail -n "${2:-100}" -f "$brain_log" ;;
        *)
            echo "Usage: scripts/dev.sh brain start|stop|restart|status|log [lines]" >&2
            return 1
            ;;
    esac
}

face() {
    case "${1:-status}" in
        start)
            if [ -n "$(face_pids)" ]; then
                echo "Face is already running."
                return 0
            fi
            if [ ! -d "$face_dir/node_modules" ]; then
                echo "Web packages are not installed - run scripts/dev.sh build." >&2
                return 1
            fi
            [ -f "$face_log" ] && mv "$face_log" "${face_log%.log}.prev.log"
            echo "Starting face on port $face_port (log $face_log)"
            (
                cd "$face_dir"
                BRAIN_PORT="$brain_port" FACE_PORT="$face_port" \
                    nohup pnpm exec vite --port "$face_port" --strictPort >"$face_log" 2>&1 &
            )
            if wait_port "$face_port" 60 face_pids; then
                echo "Face is up: http://localhost:$face_port/"
            else
                echo "Face did not come up - see $face_log" >&2
                tail -5 "$face_log" >&2
                return 1
            fi
            ;;
        stop) stop_pids "Face" face_pids ;;
        restart)
            face stop
            face start
            ;;
        status)
            if [ -z "$(face_pids)" ]; then
                echo "Face: stopped"
            else
                echo "Face: running on http://localhost:$face_port/, log $face_log"
            fi
            ;;
        log) tail -n "${2:-100}" -f "$face_log" ;;
        *)
            echo "Usage: scripts/dev.sh face start|stop|restart|status|log [lines]" >&2
            return 1
            ;;
    esac
}

usage() {
    sed -n '3,9p' "$root/scripts/dev.sh" | sed 's/^# \{0,1\}//'
}

command="${1:-status}"
[ $# -gt 0 ] && shift
case "$command" in
    build)
        # Web dependencies first: the Maven build compiles the generated TypeScript types.
        pnpm install
        mvn -B -ntp clean install "$@"
        pnpm -r build
        ;;
    brain)
        load_env
        brain "$@"
        ;;
    face)
        load_env
        face "$@"
        ;;
    start)
        load_env
        brain start
        face start
        ;;
    stop)
        load_env
        face stop
        brain stop
        ;;
    restart)
        load_env
        brain restart
        face restart
        ;;
    status)
        load_env
        brain status
        face status
        ;;
    help | -h | --help) usage ;;
    *)
        usage >&2
        exit 1
        ;;
esac
