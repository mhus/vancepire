#!/usr/bin/env bash
#
# QA lanes of the experiment framework (qa/).
#
#   scripts/qa.sh                        integration lane (@Tag("it")), no LLM, credentials stripped
#   scripts/qa.sh it [mvn args]          same, with extra Maven flags
#   scripts/qa.sh llm [mvn args]         LLM tests with one model (real token cost)
#   scripts/qa.sh all [mvn args]         integration + LLM tests (real token cost)
#   scripts/qa.sh <TestName[#method]>    one class, credentials active
#   scripts/qa.sh benchmark [mvn args]   model benchmarks (real token cost)
#   scripts/qa.sh benchmark-report [dir] rebuild the HTML report from result files
#   scripts/qa.sh ai-test|model-lab      one module
#   scripts/qa.sh <maven args>           passed to Maven inside qa/
#
# Routing LLM classes over model tiers with cost accounting: scripts/qa-llm-usage.sh
# (qa/LLM-LANE.md).
#
# Build the product first: mvn install
set -euo pipefail
cd "$(dirname "$0")/.."
root="$(pwd)"

foot_jar="server/vancepire-foot/target/vancepire-foot.jar"
if [ ! -f "$foot_jar" ]; then
    echo "$foot_jar is missing - run 'mvn install' first." >&2
    exit 1
fi

# A killed run can leave its Mongo container holding the test port.
if command -v docker >/dev/null 2>&1; then
    stray="$(docker ps -q --filter publish=47017 --filter ancestor=mongo:7.0 2>/dev/null || true)"
    if [ -n "$stray" ]; then
        echo "Removing a leftover test container on port 47017"
        docker rm -f $stray >/dev/null
    fi
fi

# Docker Desktop on macOS: Testcontainers needs the raw API socket, and Ryuk
# cannot mount it. docker-java also defaults to an API version that current
# engines reject. Existing exports win.
raw_sock="$HOME/Library/Containers/com.docker.docker/Data/docker.raw.sock"
if [ "$(uname -s)" = "Darwin" ] && [ -S "$raw_sock" ]; then
    export DOCKER_HOST="${DOCKER_HOST:-unix://$raw_sock}"
    export TESTCONTAINERS_RYUK_DISABLED="${TESTCONTAINERS_RYUK_DISABLED:-true}"
fi

mvn_qa() {
    local api="-Dapi.version=1.40"
    for arg in "$@"; do
        case "$arg" in -Dapi.version=*) api="" ;; esac
    done
    (cd qa && mvn $api "$@")
}

# The integration lane gets an empty settings file, so no provider key is ever
# seeded and a wrongly tagged test cannot reach a real model.
it_lane() {
    export VANCE_INIT_SETTINGS_FILE="$root/qa/ai-test/src/test/resources/init-settings-empty.yaml"
    mvn_qa -pl ai-test verify -Dgroups=it "$@"
}

cmd="${1:-it}"
[ "$#" -gt 0 ] && shift

case "$cmd" in
    it) it_lane "$@" ;;
    # Both stay in ai-test: a reactor-wide verify would run the benchmarks too.
    llm) mvn_qa -pl ai-test verify -Dgroups=llm -DexcludedGroups=manual "$@" ;;
    all) mvn_qa -pl ai-test verify -DexcludedGroups=manual "$@" ;;
    benchmark)
        run_id="$(date +%Y%m%d-%H%M%S)"
        log_dir="qa/benchmark/logs/$run_id"
        mkdir -p "$log_dir"
        export VANCE_BENCHMARK_RUN_ID="$run_id"
        echo "Logs: $log_dir/"
        # Two passes: the ai-test jar is installed without running its tests.
        {
            mvn_qa -pl benchmark -am install -DskipTests "$@" &&
                mvn_qa -pl benchmark verify "$@"
        } 2>&1 | tee "$log_dir/console.log"
        ;;
    benchmark-report)
        mvn_qa -pl benchmark -am test-compile -q
        (cd qa/benchmark && mvn -q exec:java \
            -Dexec.mainClass=de.mhus.vance.benchmark.result.SummaryReportBuilder \
            -Dexec.classpathScope=test \
            -Dexec.args="${1:-results}")
        ;;
    ai-test | model-lab) mvn_qa -pl "$cmd" -am verify "$@" ;;
    *Test | *Test#*)
        # Route by where the class lives, not by its name.
        if [ -n "$(find qa/model-lab/src -name "${cmd%%#*}.java" -print -quit)" ]; then
            module=model-lab
        else
            module=ai-test
        fi
        mvn_qa -pl "$module" test -Dtest="$cmd" -Dsurefire.failIfNoSpecifiedTests=false "$@"
        ;;
    *) mvn_qa "$cmd" "$@" ;;
esac
