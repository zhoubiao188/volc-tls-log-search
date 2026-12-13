#!/usr/bin/env bash
# 全量实验：造数 → 两种采集 → 8 组实验 → 检索接口计时
set -uo pipefail
cd "$(dirname "$0")/.."

export JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 19)}
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"
N=${N:-3000000}
HEAP=${HEAP:--Xmx4g}
PORT=${PORT:-18300}
mkdir -p out logs
STAMP=$(date +%Y%m%d-%H%M%S)
LOG=logs/bench-$STAMP.txt

echo ">>> 编译"
"$JAVAC" -d out -encoding UTF-8 src/main/java/com/example/volctls/*.java || exit 1

echo ">>> bench start, N=${N}"
"$JAVA" "$HEAP" -cp out com.example.volctls.Bench "$N" 2>&1 | tee "$LOG"

echo "" | tee -a "$LOG"
echo ">>> 检索接口计时（curl，含网络与 JSON 序列化）" | tee -a "$LOG"
lsof -nP -iTCP:$PORT -sTCP:LISTEN >/dev/null 2>&1 && { echo "端口 $PORT 被占用"; exit 1; }
"$JAVA" "$HEAP" -cp out com.example.volctls.ConsoleApi data/entries-merge.tsv "$PORT" >>logs/api.log 2>&1 &
API_PID=$!
for i in $(seq 1 120); do
  curl -s -o /dev/null "http://127.0.0.1:$PORT/stats" && break
  sleep 0.5
done

run() {
  local label="$1" url="$2"
  local out t
  out=$(curl -s -w '\n%{time_total}' "$url")
  t=$(echo "$out" | tail -1)
  local body
  body=$(echo "$out" | sed '$d')
  printf '  %-34s %8.3f s   %s\n' "$label" "$t" "$(echo "$body" | python3 -c 'import sys,json;d=json.load(sys.stdin);print("engine=%s hits=%d tookMs=%.1f"%(d["engine"],d["hits"],d["tookMs"]))' 2>/dev/null)" | tee -a "$LOG"
}

run "无索引·全量扫描（单线程）" "http://127.0.0.1:$PORT/search?engine=scan&level=ERROR&service=order&statusMin=500&msg=timeout&limit=1" 
run "无索引·全量扫描（8 线程）" "http://127.0.0.1:$PORT/search?engine=scan&threads=8&level=ERROR&service=order&statusMin=500&msg=timeout&limit=1"
run "走索引" "http://127.0.0.1:$PORT/search?engine=index&level=ERROR&service=order&statusMin=500&msg=timeout&limit=1"
run "走索引·宽查询（status>=500）" "http://127.0.0.1:$PORT/search?engine=index&statusMin=500&limit=1"
run "走索引·前后缀通配" "http://127.0.0.1:$PORT/search?engine=index&msg=*timeout*&limit=1"

kill $API_PID 2>/dev/null
echo ">>> 完成：$LOG"
