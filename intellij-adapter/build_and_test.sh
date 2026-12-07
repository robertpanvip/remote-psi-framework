#!/usr/bin/env bash
# Phase 3 Remote PSI 适配层：真实 IntelliJ SDK 编译 + 验证。
# 关键点：使用真实 ideaIC 2023.3.8 的 jar，绝不用 mock PSI 替代。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
CPDIR="$ART/idea-sdk-cp/lib"
OUT="$HERE/out"
SNAP="$ROOT/integration/snapshots/snapshot-5001.bin"

if [ ! -d "$CPDIR" ] || [ "$(ls "$CPDIR"/*.jar 2>/dev/null | wc -l)" -lt 5 ]; then
  echo "[error] IntelliJ SDK 未就绪。请先运行: python3 $ROOT/integration/fetch_idea_sdk.py 并解压 lib/*.jar 到 $CPDIR"
  exit 2
fi
if [ ! -f "$SNAP" ]; then
  echo "[error] Snapshot 不存在: $SNAP （先跑 integration/run_integration.sh 生成）"
  exit 2
fi

CP=$(ls "$CPDIR"/*.jar | tr '\n' ':')
rm -rf "$OUT" && mkdir -p "$OUT/test"

echo "===== [1/3] 真实 SDK 编译适配层 (Java $(javac -version 2>&1 | awk '{print $2}')) ====="
javac -cp "$CP" -d "$OUT" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java" \
  "$HERE"/src/main/java/dev/remotepsi/psi/*.java

echo "===== [2/3] 编译测试 ====="
javac -cp "$CP:$OUT" -d "$OUT/test" "$HERE"/src/test/java/dev/remotepsi/psi/*.java

echo "===== [3/3] 运行 PSI 适配层验证 ====="
java -cp "$CP:$OUT:$OUT/test" dev.remotepsi.psi.PsiAdaptersTest "$SNAP"

echo ""
echo "Phase 3 完成：适配层用真实 IntelliJ 2023.3.8 SDK 编译通过，PSI 行为验证全绿。"
