#!/usr/bin/env bash
# Usage: scripts/run-online-sequence-hotspots.sh /path/to/main-worktree
# This suite tests one nested zip output and a separate eight-column zip.
# For filtered lengths and repeated two-column joins, see run-zip-fanout.sh.
set -euo pipefail
baseline=$(cd "${1:?provide a baseline worktree}" && pwd)
head_tree=$(cd "$(dirname "$0")/.." && pwd)
if [[ "$baseline" == "$head_tree" ]]; then
    echo "Provide two different worktrees" >&2
    exit 1
fi

scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
benchmark=com.example.featuredag.performance.OnlineSequenceHotspotBenchmark
source_file="$head_tree/src/test/java/${benchmark//.//}.java"

# Both engines use exactly the benchmark source in the PR, including the output oracle.
build() {
    local tree=$1 label=$2 dependencies
    (cd "$tree" && mvn -q -DskipTests compile dependency:build-classpath \
        -Dmdep.outputFile="$scratch/$label.deps")
    dependencies=$(cat "$scratch/$label.deps")
    mkdir "$scratch/$label"
    javac -encoding UTF-8 -cp "$tree/target/classes:$dependencies" \
        -d "$scratch/$label" "$source_file"
    printf '%s' "$scratch/$label:$tree/target/classes:$dependencies" > "$scratch/$label.cp"
}
build "$baseline" main
build "$head_tree" head

for round in 1 2 3; do
    for scenario in CLEAN MISSING50 INVALID50 HIT_CLEAN HIT_MISSING50 DOUBLE_CAST WIDE_ZIP; do
        versions=(main head)
        if [[ "$round" == 2 || ( "$scenario" == MISSING50 && "$round" == 1 ) ]]; then
            versions=(head main)
        fi
        warmup=5
        requests=5000
        if [[ "$scenario" == MISSING50 ]]; then
            warmup=10
            requests=12000
        fi
        for version in "${versions[@]}"; do
            printf 'round=%d %s ' "$round" "$version"
            java -Xms1g -Xmx1g -XX:+UseZGC -XX:ActiveProcessorCount=4 \
                -cp "$(cat "$scratch/$version.cp")" "$benchmark" "$scenario" "$warmup" "$requests"
        done
    done
done
