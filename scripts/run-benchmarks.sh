#!/usr/bin/env bash
# Runs every Phase 8 benchmark against real local node processes and writes bench/results/*.json.
# Took 11 minutes on an M1 laptop (each load configuration runs 3 times). Close other heavy
# programs first: all nodes share this machine's CPU and disk. On a Mac, keep the lid open and run
#   caffeinate -i -m ./scripts/run-benchmarks.sh
# so it cannot idle-sleep; a run during which the machine slept is refused anyway (SleepWatch).
# Then: ./gradlew resultsTables -Pwrite   (rewrites the results tables in README.md)
set -euo pipefail
cd "$(dirname "$0")/.."

./gradlew --no-daemon -q classes
./gradlew --no-daemon -q bench -Pnodes=3 -Pclients=16 -Pseconds=30 -Pout=bench/results/load-3-nodes.json
./gradlew --no-daemon -q bench -Pnodes=5 -Pclients=16 -Pseconds=30 -Pout=bench/results/load-5-nodes.json
./gradlew --no-daemon -q bench -Pnodes=3 -Pclients=1 -Pseconds=30 -Pout=bench/results/load-3-nodes-1-client.json
./gradlew --no-daemon -q bench -Pnodes=3 -Pclients=16 -Pseconds=30 -Pmax-batch=1 \
  -Pout=bench/results/load-3-nodes-no-group-commit.json
./gradlew --no-daemon -q failover -Pkills=25 -Pout=bench/results/failover.json
./gradlew --no-daemon -q failover -Pkills=25 -Preconnect-max-ms=1000 \
  -Pout=bench/results/failover-reconnect-1000ms.json
./gradlew --no-daemon -q clusterCheck -Pout=bench/results/cluster-check.json
