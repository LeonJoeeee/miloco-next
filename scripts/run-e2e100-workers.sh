#!/usr/bin/env bash
# Start one isolated JUnit JVM per CUDA device argument. JAVA_TOOL_OPTIONS can carry
# additional -Dmiloco.test.model.dir or -Dmiloco.e2e100.allowFailures properties.
set -euo pipefail
if (( $# < 3 )); then
    echo "Usage: $0 FIXTURE_DIR REPORT_DIR CUDA_DEVICE [CUDA_DEVICE ...]" >&2
    exit 2
fi
fixtures=$(realpath "$1")
mkdir -p "$2"
report_root=$(realpath "$2")
reports=$(mktemp -d "$report_root/run-XXXXXXXX")
shift 2
worker_count=$#
repo=$(cd "$(dirname "$0")/.." && pwd)
cd "$repo"
./gradlew --offline --quiet :core-harness:writeE2e100Classpath
classpath=$(<core-harness/build/e2e100/runtime-classpath.txt)
jni="$repo/build/host-jni"
java_bin=${JAVA_HOME:+$JAVA_HOME/bin/}java
pids=()
stop_workers() {
    for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
}
trap 'stop_workers; exit 130' INT
trap 'stop_workers; exit 143' TERM
run_workers() {
    local spec gpu weight index stem pid status=0
    local weights_csv=""
    for spec in "$@"; do
        weight="${spec#*:}"
        if [[ "$spec" != *:* ]]; then weight="1"; fi
        weights_csv="${weights_csv:+$weights_csv,}$weight"
    done
    for spec in "$@"; do
        gpu="${spec%%:*}"
        index=$((${#pids[@]} + 1))
        stem="$reports/shard-$index-of-$worker_count"
        CUDA_VISIBLE_DEVICES="$gpu" "$java_bin" -Xmx4g \
            "-Djava.library.path=$jni" "-Dmiloco.host.jni.dir=$jni" \
            -Dmiloco.e2e100.enabled=true -Dmiloco.e2e100.mode=optimized \
            "-Dmiloco.e2e100.shard=$index/$worker_count" \
            "-Dmiloco.e2e100.shardWeights=$weights_csv" \
            "-Dmiloco.e2e100.fixtures=$fixtures" \
            "-Dmiloco.e2e100.out=$stem.json" -cp "$classpath" org.junit.runner.JUnitCore \
            com.miloco.core.harness.Household100SampleE2eTest >"$stem.log" 2>&1 &
        pids+=("$!")
        echo "Shard $index/$worker_count on CUDA $gpu (weight=${spec#*:}) · $stem.log"
    done
    for pid in "${pids[@]}"; do
        wait "$pid" || status=1
    done
    return "$status"
}
# Elapsed time across concurrent workers, including model loads and report writes.
TIMEFORMAT='All workers elapsed %3R s'
time run_workers "$@"
