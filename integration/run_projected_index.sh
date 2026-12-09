#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Phase 11 路线① 跨文档投影索引集成测试：Go semanticserver(投影索引) + Java 本地查询。
# 验证：Go 算索引 -> Java 一次性拉快照 -> 本地零 RPC 跨文档查询 -> generation 换代。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/integration"
CLASSES="$HERE/classes-p11"

echo "============================================================"
echo " Phase 11 跨文档投影索引测试 (Go server <-> Java local query)"
echo "============================================================"

rm -rf "$CLASSES"; mkdir -p "$CLASSES"

(cd "$ROOT/runtime-go" && go build -o "$HERE/semanticserver" ./cmd/semanticserver)

javac -d "$CLASSES" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/Json.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/document/DocumentMirror.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/document/TextEdit.java" \
  "$ROOT/intellij-adapter/src/main/java/dev/remotepsi/psi/SemanticRpcClient.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TcpRpcChannel.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/ProjectedIndex.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TcpSemanticRpcClient.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/ProjectedIndexTest.java"

java -cp "$CLASSES" dev.remotepsi.semantic.ProjectedIndexTest "$HERE/semanticserver"

echo ""
echo "============================================================"
echo " Phase 11 跨文档投影索引测试通过"
echo "============================================================"
