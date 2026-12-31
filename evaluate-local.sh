#!/usr/bin/env bash
# Локальна перевірка без SDKMAN та Hyperfine. Для офіційного запуску див. README.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p target/classes
java -m jdk.compiler/com.sun.tools.javac.Main -encoding UTF-8 -d target/classes src/main/java/dev/morling/onebrc/CalculateAverage_WR43A.java
java -Dfile.encoding=UTF-8 -cp target/classes dev.morling.onebrc.CalculateAverage_WR43A src/test/resources/measurements.txt > target/sample.out
diff -u src/test/resources/measurements.out target/sample.out
echo "Малий тест пройдено."
if [[ ${1:-} == --sample ]]; then exit 0; fi
input=${1:-measurements_1B.txt}
expected=${2:-measurements_1B.out}
if [[ ! -s "$input" || ! -s "$expected" ]]; then
    echo "Потрібні дані та еталон до них. Див. README." >&2
    exit 1
fi
out=target/local-result.out
time java -Dfile.encoding=UTF-8 -cp target/classes dev.morling.onebrc.CalculateAverage_WR43A "$input" > target/full.out
diff -q "$expected" target/full.out
mv target/full.out "$out"
echo "Результат збігається з еталоном: $out"
