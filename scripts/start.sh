#!/usr/bin/env bash
# 单独起一个检索接口，方便手动 curl 观察
set -uo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 19)}
PORT=${PORT:-18300}
ENTRIES=${ENTRIES:-data/entries-merge.tsv}
nohup "$JAVA_HOME/bin/java" ${HEAP:--Xmx4g} -cp out com.example.volctls.ConsoleApi "$ENTRIES" "$PORT" >logs/api.log 2>&1 &
echo $! > logs/api.pid
echo "started pid=$(cat logs/api.pid) port=$PORT entries=$ENTRIES"
for i in $(seq 1 120); do
  curl -s -o /dev/null "http://127.0.0.1:$PORT/stats" && { echo "ready"; exit 0; }
  sleep 0.5
done
echo "启动超时，见 logs/api.log"
exit 1
