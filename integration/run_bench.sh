#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# PSI 树查询 Benchmark（整改 P1-4）：先测数据，再决定是否扩展 NodeRecord 协议。
# 结构：fanout（高扇出）与 chain（深嵌套）× 1k / 10k / 100k 节点。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
JDK="${JDK25:-$ART/jdk25}"
BENCH_DIR="$HERE/bench"
CLASSES="$BENCH_DIR/classes"

mkdir -p "$BENCH_DIR" "$CLASSES"
(cd "$ROOT/runtime-go" && go build -o "$HERE/benchgen" ./cmd/benchgen)

"$JDK/bin/javac" -d "$CLASSES" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotValidator.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/PsiQueryBench.java"

for shape in fanout chain; do
  for n in 1000 10000 100000; do
    snapId=$(( 7100 + n / 1000 ))
    if [ "$shape" = "chain" ]; then snapId=$(( 7200 + n / 1000 )); fi
    "$HERE/benchgen" -shape "$shape" -n "$n" -out "$BENCH_DIR" \
      -snapshot "$snapId" >/dev/null
    echo "---- $shape n=$n ----"
    "$JDK/bin/java" -cp "$CLASSES" dev.remotepsi.reader.PsiQueryBench \
      "snapshot=$BENCH_DIR/snapshot-$snapId.bin" "shape=$shape" iters=1000
  done
done
