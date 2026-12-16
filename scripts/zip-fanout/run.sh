#!/usr/bin/env bash
# Arguments: baseline classes, candidate classes, isolated benchmark classpath, matrix, output folder, fusion flag
set -euo pipefail
mkdir -p "$5/raw"
for seed in ${SEEDS:-42 43}; do
    label="$5/raw/p$seed"
    echo "START $seed $(date -u +%T)"
    taskset -c "${BENCH_CPUS:-2,3,4,5}" java -Dzip.fusion="$6" -XX:-UsePerfData -XX:ActiveProcessorCount=4 \
        -Xms2g -Xmx2g -XX:+UseZGC -Dzip.prelude="${PRELUDE:-4000}" \
        "-Xlog:gc*=info,safepoint=info,jit+compilation=debug:file=$label.log:timenanos,level,tags:filecount=0" \
        -cp "$3" com.example.featuredag.performance.ZipFanoutBenchmark "$1" "$2" "$4" "$seed" "$label.csv"
    echo "END $seed $(date -u +%T)"
done
