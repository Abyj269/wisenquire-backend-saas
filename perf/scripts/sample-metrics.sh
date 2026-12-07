#!/usr/bin/env bash
# Phase 0.5: samples the API's Prometheus metrics (management port, 127.0.0.1:19090) and the containers' CPU every
# 5 seconds until stopped. Output: one "<epoch> <metric line>" per sample in $1 (metrics) and docker stats in $1.docker.
#   perf/scripts/sample-metrics.sh <outfile>      (run-baseline.sh starts and stops it around each scenario)
OUT="$1"; : > "$OUT"; : > "$OUT.docker"
URL="${METRICS_URL:-http://127.0.0.1:19090/actuator/prometheus}"
KEEP='^(hikaricp_connections_(active|idle|pending|max|timeout_total|acquire_seconds_(sum|count|max))|jvm_gc_pause_seconds_(sum|count|max)|process_cpu_usage|system_cpu_usage|jvm_memory_used_bytes\{area="heap"|jvm_threads_live_threads|http_server_requests_active_seconds_active_count|executor_(active|queued)_)'
rm -f "$OUT.stop"
while [[ ! -e "$OUT.stop" ]]; do   # run-baseline.sh creates <outfile>.stop to end it (kill is unreliable in Git Bash)
  now=$(date +%s)
  curl -s -m 4 "$URL" | grep -E "$KEEP" | sed "s/^/$now /" >> "$OUT"
  docker stats --no-stream --format "$now {{.Name}} {{.CPUPerc}} {{.MemUsage}}" 2>/dev/null | grep wisenquire-staging >> "$OUT.docker"
  sleep 5
done
