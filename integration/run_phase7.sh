#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Phase 7 跨进程语义 RPC 集成测试：Go semanticserver(TCP) + Java client。
# 关键点：真实本地 TCP 通道；异步非阻塞；过期结果丢弃；三组性能对照。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/integration"
CLASSES="$HERE/classes-p7"

echo "============================================================"
echo " Phase 7 跨进程语义 RPC 测试 (Go TCP server <-> Java client)"
echo "============================================================"

rm -rf "$CLASSES"; mkdir -p "$CLASSES"

(cd "$ROOT/runtime-go" && go build -o "$HERE/semanticserver" ./cmd/semanticserver)

javac -d "$CLASSES" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/Json.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/document/DocumentMirror.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/document/TextEdit.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/ProjectedIndex.java" \
  "$ROOT/intellij-adapter/src/main/java/dev/remotepsi/psi/SemanticRpcClient.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TcpRpcChannel.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TcpSemanticRpcClient.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/SemanticRpcTest.java"

echo "[run] Java SemanticRpcTest -> Go semanticserver (本地 TCP, 独立进程)"
java -cp "$CLASSES" dev.remotepsi.semantic.SemanticRpcTest "$HERE/semanticserver"

echo ""
echo "============================================================"
echo " Phase 7 跨进程语义 RPC 测试通过"
echo "============================================================"
