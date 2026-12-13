#!/usr/bin/env bash
set -uo pipefail
cd "$(dirname "$0")/.."
if [ -f logs/api.pid ]; then
  kill "$(cat logs/api.pid)" 2>/dev/null && echo "stopped $(cat logs/api.pid)"
  rm -f logs/api.pid
else
  pkill -f com.example.volctls.ConsoleApi && echo "killed by name" || echo "not running"
fi
