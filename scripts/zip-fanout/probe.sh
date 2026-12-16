#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
for variant in base patch; do
    if [[ $variant == base ]]; then tree="$1";else tree="$2";fi
    tmp="$3/diagnostic/$variant"
    mkdir -p "$tmp"
    cp="$tree/target/classes:$4"
    python3 "$here/instrument.py" "$tree/src/main/java/com/example/featuredag/operator/builtin/ZipConcatOperator.java" "$tmp/ZipConcatOperator.java"
    javac -cp "$cp" -d "$tmp" "$tmp/ZipConcatOperator.java" "$here/ZipCounts.java"
    java -Dzip.fusion="$6" -Xms512m -Xmx2g -XX:ActiveProcessorCount=4 -cp "$tmp:$cp" ZipCounts "$5" >"$3/counts-$variant.csv"
done
