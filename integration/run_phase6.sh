#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Phase 6 跨进程文档同步集成测试：Go documentserver（语言服务）+ Java 客户端。
# 关键点：Go 与 Java 两个独立进程；TextEdit 偏移 UTF-16，双向逐字节比对。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/integration"
SNAP_DIR="$HERE/snapshots-p6"
CLASSES="$HERE/classes-p6"

echo "============================================================"
echo " Phase 6 跨进程文档同步测试 (Go documentserver <-> Java client)"
echo "============================================================"

rm -rf "$SNAP_DIR" "$CLASSES"; mkdir -p "$SNAP_DIR" "$CLASSES"

(cd "$ROOT/runtime-go" && go build -o "$HERE/documentserver" ./cmd/documentserver)

javac -d "$CLASSES" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotValidator.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/Json.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/ControlChannel.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/document/TextEdit.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/document/DocumentMirror.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/document/DocumentSyncClient.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/document/DocumentSyncTest.java"

echo "[run] Java DocumentSyncTest -> Go documentserver (独立进程)"
java -cp "$CLASSES" dev.remotepsi.document.DocumentSyncTest \
  "$HERE/documentserver" "$SNAP_DIR"

echo ""
echo "============================================================"
echo " Phase 6 跨进程文档同步测试通过"
echo "============================================================"
