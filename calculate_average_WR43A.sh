#!/usr/bin/env bash
set -eu
exec java -XX:-UsePerfData -Xmx256m -Dfile.encoding=UTF-8 -cp target/classes dev.morling.onebrc.CalculateAverage_WR43A "$@"
