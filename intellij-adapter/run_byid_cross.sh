#!/usr/bin/env bash
# 跨进程验证：Go 通过反向 SPSC 环调 Java 的 getXxxById（纯 uint64 id）。
#   Java ByIdServerProbe 打开 arena 并服务；Go byidprobe 创建 arena 并发命令。
# 前置：JDK25 在 artifact/jdk25；Go 1.21 在 PATH。
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
JDK="$ART/jdk25"
ARENA="/dev/shm/rpsi-byid-probe"
OUT="/tmp/byid-cross-classes"

echo "===== 1. compile Java byId server + probe ====="
rm -rf "$OUT" && mkdir -p "$OUT"
"$JDK/bin/javac" -d "$OUT" \
  "$HERE/src/main/java/dev/remotepsi/psi/ByIdCommandServer.java" \
  "$HERE/src/test/java/dev/remotepsi/psi/ByIdServerProbe.java" || exit 1

echo "===== 2. build Go byId client probe ====="
(cd "$ROOT/runtime-go" && go build -o /tmp/byidprobe ./cmd/byidprobe) || exit 1

echo "===== 3. run cross-process ====="
rm -f "$ARENA"
"$JDK/bin/java" -cp "$OUT" dev.remotepsi.psi.ByIdServerProbe "$ARENA" 6000 > /tmp/byid-java.log 2>&1 &
JPID=$!
BYID_PROBE_WAIT_MS=1000 /tmp/byidprobe -arena "$ARENA" > /tmp/byid-go.log 2>&1
GPID=$?
wait $JPID 2>/dev/null
echo "--- Go ---"; grep -E '^(OK|FAIL|RESULT|ARENA_READY)' /tmp/byid-go.log
echo "--- Java ---"; grep -E 'JAVA_BYID' /tmp/byid-java.log
exit $GPID
