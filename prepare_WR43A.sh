#!/bin/bash
#
#  Copyright 2023 The original authors
#
#  Licensed under the Apache License, Version 2.0 (the "License");
#  you may not use this file except in compliance with the License.
#  You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
#  limitations under the License.
#


source "$HOME/.sdkman/bin/sdkman-init.sh"
sdk use java 21.0.1-graal 1>&2 || exit 1

if [ ! -x target/WR43A-image ]; then
  (
    set -eo pipefail
    main=dev.morling.onebrc.CalculateAverage_WR43A
    flags=(-J-Xmx5g --no-fallback -O3 -march=native --gc=epsilon
           -H:+UnlockExperimentalVMOptions -H:TuneInlinerExploration=1 -H:-GenLoopSafepoints -H:-UnlockExperimentalVMOptions)

    # Generate a separate training file without reading the benchmark input.
    train=$(mktemp -d "$PWD/target/wr43a-profile.XXXXXXXX")
    cpdir="$PWD/target/classes"
    (cd "$train" && java -Xmx256m -cp "$cpdir" dev.morling.onebrc.CreateMeasurements 10000000)
    native-image -J-Xmx5g --no-fallback --pgo-instrument -march=native --gc=epsilon \
      -cp target/classes -o "$train/instrument" "$main"
    numactl --physcpubind=0-7 "$train/instrument" -XX:ProfilesDumpFile="$train/stations.iprof" \
      "$train/measurements.txt" > "$train/output.txt"
    flags+=("--pgo=$train/stations.iprof")

    native-image "${flags[@]}" -cp target/classes -o target/WR43A-image "$main"
  ) || exit 1
fi
