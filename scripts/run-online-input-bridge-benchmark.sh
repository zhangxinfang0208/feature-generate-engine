#!/usr/bin/env bash
# Usage: scripts/run-online-input-bridge-benchmark.sh /path/to/current-engine-all.jar [output-directory]
set -euo pipefail
repo_root=$(cd "$(dirname "$0")/.." && pwd)
engine_jar=$(realpath "${1:?provide the #65 or newer engine -all.jar}")
output_dir=${2:-"$repo_root/online-code/target/bridge-benchmark"}
mkdir -p "$output_dir"
output_dir=$(cd "$output_dir" && pwd)
if [[ -e "$output_dir/raw.csv" ]]; then
    echo "Choose a new output directory; raw.csv already exists." >&2
    exit 1
fi
fusion=${FUSION_ENABLED:-false}
if [[ "$fusion" != true && "$fusion" != false ]]; then
    echo "FUSION_ENABLED must be true or false." >&2
    exit 1
fi
match_type=${MATCH_KEY_TYPE:-INT}
if [[ "$match_type" != INT && "$match_type" != STRING ]]; then
    echo "MATCH_KEY_TYPE must be INT or STRING." >&2
    exit 1
fi
rounds=${ROUNDS:-3}
warmup=${WARMUP_SECONDS:-5}
bridge_requests=${BRIDGE_REQUESTS:-3000}
end_requests=${END_TO_END_REQUESTS:-1000}
for value in "$rounds" "$warmup" "$bridge_requests" "$end_requests"; do
    if [[ ! "$value" =~ ^[0-9]+$ ]] || (( value < 1 )); then
        echo "Round, warmup and request counts must be positive integers." >&2
        exit 1
    fi
done
classes="$output_dir/classes"
mkdir -p "$classes"
javac --release 21 -encoding UTF-8 -cp "$engine_jar" -d "$classes" \
    "$repo_root/online-code/DagEngineBridgeInputs.java" \
    "$repo_root/online-code/src/test/java/DagEngineBridgeInputsBenchmark.java"
{
    java -version 2>&1
    printf 'fusion_enabled=%s\n' "$fusion"
    printf 'match_key_type=%s\n' "$match_type"
    printf 'engine_jar=%s\n' "$engine_jar"
    sha256sum "$engine_jar"
    git -C "$repo_root" rev-parse HEAD
    printf 'JVM=-Xms1g -Xmx1g -XX:+UseZGC -XX:ActiveProcessorCount=4\n'
    printf 'bases=320 outputs=320 candidates=300 history=365 pool=4\n'
    printf 'rounds=%s warmup_seconds=%s bridge_requests=%s end_requests=%s\n' \
        "$rounds" "$warmup" "$bridge_requests" "$end_requests"
} > "$output_dir/environment.txt"
printf 'round,scenario,mode,warmup_seconds,requests,thread_cpu_ms,process_cpu_ms,bytes_per_request,p50_ms,p99_ms,elapsed_seconds,zgc_cycles,zgc_cycle_ms\n' > "$output_dir/raw.csv"
for ((round=1; round<=rounds; round++)); do
    for scenario in CLEAN MISSING50; do
        modes=(ROW_BRIDGE COLUMN_BRIDGE NATIVE_COLUMN_BRIDGE
               ROW_END_TO_END COLUMN_END_TO_END COLUMN_RESULT_END_TO_END NATIVE_COLUMN_RESULT_END_TO_END)
        if (( round % 2 == 0 )); then
            modes=(NATIVE_COLUMN_BRIDGE COLUMN_BRIDGE ROW_BRIDGE
                   NATIVE_COLUMN_RESULT_END_TO_END COLUMN_RESULT_END_TO_END COLUMN_END_TO_END ROW_END_TO_END)
        fi
        for mode in "${modes[@]}"; do
            requests=$end_requests
            if [[ "$mode" == *_BRIDGE ]]; then requests=$bridge_requests; fi
            printf 'Running round=%s scenario=%s mode=%s\n' "$round" "$scenario" "$mode" >&2
            java -Dbridge.fusionEnabled="$fusion" -Dbridge.matchKeyType="$match_type" \
                -Xms1g -Xmx1g -XX:+UseZGC -XX:ActiveProcessorCount=4 \
                -cp "$classes:$engine_jar" DagEngineBridgeInputsBenchmark \
                "$mode" "$scenario" "$warmup" "$requests" "$round" \
                | tee -a "$output_dir/raw.csv"
        done
    done
done
