#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Phase 5 跨进程生命周期集成测试：Go lifecycleserver（控制面权威）+ Java 客户端。
# 关键点：Go 与 Java 是两个独立进程；控制消息经 line-JSON 通道，快照经只读 mmap。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/integration"
SNAP_DIR="$HERE/snapshots-p5"
CLASSES="$HERE/classes-p5"

echo "============================================================"
echo " Phase 5 跨进程生命周期测试 (Go control server <-> Java client)"
echo "============================================================"

rm -rf "$SNAP_DIR" "$CLASSES"; mkdir -p "$SNAP_DIR" "$CLASSES"

# 编译 Go 控制服务与 writer
(cd "$ROOT/runtime-go" && go build -o "$HERE/lifecycleserver" ./cmd/lifecycleserver)
(cd "$ROOT/runtime-go" && go build -o "$HERE/gowriter" ./cmd/gowriter)

# 编译 Java 生命周期客户端
javac -d "$CLASSES" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotValidator.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/Json.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/ControlChannel.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/SnapshotLifecycle.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/LifecycleTest.java"

# 生成 3 个真实快照（V1/V2/V3），文本不同
"$HERE/gowriter" -src 'func 加法(甲, 乙) { return 甲; }' -out "$SNAP_DIR" \
  -session 9001 -document 100 -tree 1001 -snapshot 7001 -version 10 > /dev/null
"$HERE/gowriter" -src 'func 加法(甲, 乙) { return 甲 + 乙; }' -out "$SNAP_DIR" \
  -session 9001 -document 100 -tree 1001 -snapshot 7002 -version 11 > /dev/null
"$HERE/gowriter" -src 'func 加法(甲, 乙, 丙) { return 甲 + 乙 + 丙; }' -out "$SNAP_DIR" \
  -session 9001 -document 100 -tree 1001 -snapshot 7003 -version 12 > /dev/null

echo "[run] Java LifecycleTest -> Go lifecycleserver (独立进程)"
java -cp "$CLASSES" dev.remotepsi.lifecycle.LifecycleTest \
  "$HERE/lifecycleserver" "$SNAP_DIR" \
  "7001:10:snapshot-7001.bin" "7002:11:snapshot-7002.bin" "7003:12:snapshot-7003.bin"

echo ""
echo "============================================================"
echo " Phase 5 跨进程生命周期测试通过"
echo "============================================================"
