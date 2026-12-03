#!/bin/bash
# Runs one phase of the M5 benchmark (gradual, spike or sustained): YCSB workload A on the loaded records, at a list of
# target rates, one step after the other. Runs on the bench client, see procedure.md, step 6.
#
#   PHASE=gradual STEPS=20:300,30:300,40:300 ./run-phase.sh
#
# STEPS is a comma-separated list of "<operations a second>:<seconds>", with no spaces, so it needs no quotes when it is
# sent over SSH from Windows or macOS. Each step is one run of run-benchmark.sh. Between two steps YCSB starts again,
# which takes a few seconds.
# Outputs go to ~/results/<UTC time>-<phase>/: steps.txt (rate and UTC start and end of each step, read by
# export_metrics.py) and one folder per step with the YCSB output.
set -euo pipefail

PHASE=${PHASE:?set PHASE, for example PHASE=gradual}
STEPS=${STEPS:?set STEPS, for example STEPS=20:300,40:300}
THREADS=${THREADS:-16}

DIR=$HOME/results/$(date -u +%Y%m%dT%H%M%SZ)-$PHASE
mkdir -p "$DIR"
echo "step rate_ops_per_second seconds start_utc end_utc" > "$DIR/steps.txt"
echo "Phase $PHASE: $STEPS, $THREADS threads. Results: $DIR"

number=0
for step in ${STEPS//,/ }; do
  number=$((number + 1))
  rate=${step%%:*}
  seconds=${step##*:}
  # YCSB 0.17 crashes when a thread gets less than about 0.5 operations a second: the wait between its operations no
  # longer fits in an int. So a step with a rate below the thread count uses as many threads as its rate.
  threads=$THREADS
  if [ "$rate" -lt "$THREADS" ]; then
    threads=$rate
  fi
  start=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  echo
  echo "=== $PHASE step $number: $rate ops/s for $seconds s with $threads threads, from $start"
  if ! RESULTS="$DIR/step$number-r$rate" LABEL="$PHASE-step$number" SKIP_LOAD=1 TARGET="$rate" DURATION="$seconds" \
      THREADS="$threads" ./run-benchmark.sh > "$DIR/step$number.out" 2>&1; then
    echo "Step $number ended with an error, see $DIR/step$number.out"
  fi
  end=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  echo "$number $rate $seconds $start $end" >> "$DIR/steps.txt"
  grep -E '^\[(OVERALL|READ|UPDATE)\], (Throughput|99thPercentileLatency)' "$DIR/step$number-r$rate/run.txt" || true
  grep -E '^(No failed operations|FAILED OPERATIONS)' "$DIR/step$number.out" || true
done

echo
echo "Phase $PHASE done."
cat "$DIR/steps.txt"
echo "Results: $DIR"
