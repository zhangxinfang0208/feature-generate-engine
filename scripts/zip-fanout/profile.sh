#!/usr/bin/env bash
# Arguments: base classes, patch classes, benchmark classpath, output folder
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
pkg=com.example.featuredag.performance
for version in base patch; do
    if [[ $version == base ]];then classes=$1;else classes=$2;fi
    dir="$4/profile/$version"
    mkdir -p "$dir"
    echo "Profiling $version $(date -u +%T)"
    taskset -c "${BENCH_CPUS:-2,3,4,5}" java -XX:ActiveProcessorCount=4 -Xms2g -Xmx2g -XX:+UseZGC \
        -XX:FlightRecorderOptions=stackdepth=128 \
        "-XX:StartFlightRecording=settings=$here/zip.jfc,filename=$dir/zip.jfr,dumponexit=true" \
        -cp "$classes:$3" "$pkg.ZipFanoutProfile"
    java -XX:ActiveProcessorCount=2 -cp "$classes:$3" "$pkg.JfrFlamegraphExporter" \
        "$dir/zip.jfr" "$dir" "$pkg.ZipFanoutProfile.measure"
done
