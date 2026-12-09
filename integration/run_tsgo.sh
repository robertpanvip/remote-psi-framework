#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Remote PSI Runtime - TypeScript 7 / tsgo 桥接端到端验证
# 链路：Java 客户端 -> Go tsgoserver -> tsc --lsp --stdio
# IDEA 侧仍然只消费 Snapshot + PSI + SemanticRpcClient，不直接接触 LSP。
# 后端可插拔：TSGO_TSC=/path/to/tsrs bash run_tsgo.sh 可零改动切换到 tsrs（Rust 移植）后端，
# 已实测 15 passed, 0 failed（见 docs/08 §5.11）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/integration"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
TSGO_DIR="$ART/tsgo"
TSC="${TSGO_TSC:-$TSGO_DIR/node_modules/.bin/tsc}"
OUT_DIR="$ART/tsgo-snapshots"
ROOT_URI="${TSGO_ROOT_URI:-file:///tmp/tsgo-e2e}"

echo "============================================================"
echo " tsgo Remote PSI 端到端验收 (Java client -> Go bridge -> tsc LSP)"
echo "============================================================"

if [ ! -x "$TSC" ]; then
  echo "[setup] 安装 TypeScript 7 (tsgo) ..."
  mkdir -p "$TSGO_DIR"
  npm install --prefix "$TSGO_DIR" typescript@7.0.2 \
    --registry=https://registry.npmjs.org --no-audit --no-fund
fi

echo "[build] 编译 Go tsgoserver 与 Java 客户端 ..."
(cd "$ROOT/runtime-go" && go build -o "$HERE/tsgoserver" ./cmd/tsgoserver)
CLASSES="$HERE/tsgo-classes"
rm -rf "$CLASSES"; mkdir -p "$CLASSES"
javac -d "$CLASSES" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotValidator.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/Json.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TcpRpcChannel.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TcpSemanticRpcClient.java" \
  "$ROOT/intellij-adapter/src/main/java/dev/remotepsi/psi/SemanticRpcClient.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TsgoRpcTest.java"

echo "[run] 启动桥接进程并执行验收 ..."
java -cp "$CLASSES" dev.remotepsi.semantic.TsgoRpcTest \
  "$HERE/tsgoserver" "$TSC" "$OUT_DIR" "$ROOT_URI"

echo ""
echo "============================================================"
echo " tsgo 端到端验收通过（诊断/跳转/重命名/补全）"
echo "============================================================"
