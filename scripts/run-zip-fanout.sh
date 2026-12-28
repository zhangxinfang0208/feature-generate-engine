#!/usr/bin/env bash
# Usage: bash scripts/run-zip-fanout.sh <baseline tree> <candidate tree> [output folder]
# Both versions must have compatible public APIs and runtime dependencies.
set -euo pipefail
export PYTHONDONTWRITEBYTECODE=1
root=$(cd "$(dirname "$0")/.." && pwd)
tools="$root/scripts/zip-fanout"
base=$(cd "${1:?provide a baseline source tree}" && pwd)
patch=$(cd "${2:?provide a candidate source tree}" && pwd)
if [[ "$base" == "$patch" ]]; then echo 'Use separate source trees' >&2; exit 1; fi
out=${3:-"$root/target/zip-$(date +%Y%m%d-%H%M%S)"}
if [[ -e "$out" ]]; then echo "Output already exists: $out" >&2; exit 1; fi
mkdir -p "$out"
out=$(cd "$out" && pwd)
echo "Output $out"
plan=(--write "$out/matrix.csv")
if [[ -z ${MATRIX:-} ]]; then plan+=(--full); fi
if [[ ${SMOKE:-0} == 1 ]]; then
    plan+=(--smoke)
    export SEEDS=42 PRELUDE=4
fi
python3 "$tools/check_workload.py" "${MATRIX:-$tools/matrix.csv}" "${plan[@]}" | tee "$out/coverage.txt"
taskset -c "${BENCH_CPUS:-2,3,4,5}" true
python3 -c 'import numpy'
{
    for tree in "$base" "$patch" "$root"; do
        git -C "$tree" rev-parse HEAD 2>/dev/null || echo "no Git revision"
        if [[ -n $(git -C "$tree" status --porcelain -- src scripts 2>/dev/null) ]]; then
            echo "local changes in src or scripts"
        fi
    done
    java -version 2>&1
    python3 -c 'import sys,numpy; print("Python",sys.version.split()[0],"NumPy",numpy.__version__)'
    uname -smr
    echo "cpus=${BENCH_CPUS:-2,3,4,5} seeds=${SEEDS:-42 43} prelude=${PRELUDE:-4000}"
    echo "smoke=${SMOKE:-0} profile=${PROFILE:-0} heap=2g gc=ZGC"
} > "$out/environment.txt"
# Build the two tested trees and the test harness separately. Do not use an
# instrumented operator or an engine implementation on the runner's classpath.
harness_profiles=()
if [[ ${PROFILE:-0} == 1 && ${SMOKE:-0} != 1 ]]; then
    harness_profiles=(-Pjdk21-benchmarks)
fi
(cd "$root" && mvn -q -DskipTests "${harness_profiles[@]}" test-compile dependency:build-classpath \
    -Dmdep.outputFile=target/zip-fanout.cp)
for tree in "$base" "$patch"; do (cd "$tree" && mvn -q -DskipTests compile);done
cp="$root/target/test-classes:$(cat "$root/target/zip-fanout.cp")"
# Check BOTH paths before timing. Keep raw samples, probes and JFR isolated by mode.
for fusion in false true; do
    dir="$out/fusion-$fusion"
    mkdir -p "$dir/raw"
    cp "$out/matrix.csv" "$dir/matrix.csv"
    echo "$fusion" > "$dir/fusion.txt"
    bash "$tools/probe.sh" "$base" "$patch" "$dir" "$cp" "$dir/matrix.csv" "$fusion"
    python3 "$tools/check_workload.py" "$dir/matrix.csv" --probe "$dir" | tee -a "$out/coverage.txt"
done
for fusion in false true; do
    dir="$out/fusion-$fusion"
    echo "Timing fusion=$fusion"
    bash "$tools/run.sh" "$base/target/classes" "$patch/target/classes" "$cp" "$dir/matrix.csv" "$dir" "$fusion" | tee "$dir/run.out"
    python3 "$tools/analyze.py" "$dir" | tee "$dir/summary.txt"
    if [[ ${PROFILE:-0} == 1 && ${SMOKE:-0} != 1 ]]; then
        bash "$tools/profile.sh" "$base/target/classes" "$patch/target/classes" "$cp" "$dir" "$fusion"
        python3 "$tools/profile_summary.py" "$dir/profile"
    fi
done
