#!/usr/bin/env bash
# 阶段 1：紧凑协议低分配建树——等价性闸门 + 分规模性能基准。
# 复用 run_bugfix_verify.sh 的 IDEA 2026.2 环境；生成多规模快照，输出可解析 BENCH 行。
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
SDK="$ART/idea-sdk-262"
JDK="$ART/jdk25"
KSTD="$ART/idea-2026.2-full/plugins/Kotlin/kotlinc/lib/kotlin-stdlib.jar"
TF_JAR="$ART/test-framework-262.8665.258.jar"
TF_CORE="$ART/test-framework-core-262.8665.258.jar"
TF_COMMON="$ART/test-framework-common-262.8665.258.jar"
JETCHECK="$ART/jetCheck-0.2.2.jar"
JUNIT="$ART/junit-4.13.2.jar"
HAMCREST="$ART/hamcrest-core-1.3.jar"
OUT="$ART/probe-262"
SNAPDIR="$ART/compact-bench-snaps"
export GOTOOLCHAIN=auto GOSUMDB=sum.golang.org

for f in "$JDK/bin/java" "$SDK/lib/platform-loader.jar" "$TF_JAR" "$JUNIT"; do
  [ -e "$f" ] || { echo "[error] 缺少依赖: $f"; exit 2; }
done

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 生成多规模源码 + 快照 ====="
mkdir -p "$SNAPDIR" "$ART/compact-edge-snaps"
(cd "$ROOT/runtime-go" && go build -o "$ART/gowriter-bench" ./cmd/gowriter) || exit 1
(cd "$ROOT/runtime-go" && go build -o "$ART/deepchain" ./cmd/deepchain) || exit 1
python3.11 - "$SNAPDIR" <<'PY'
import sys, os
d = sys.argv[1]
specs = [("tiny", 1), ("n1k", 1000), ("n10k", 10000), ("n50k", 50000), ("n100k", 100000)]
for label, n in specs:
    p = os.path.join(d, label + ".gx")
    with open(p, "w") as f:
        for i in range(n):
            f.write("func f%d(a, b) { return a + b; }\n" % i)
    print(label, n, os.path.getsize(p))
PY

declare -A SNAP
i=0
for label in tiny n1k n10k n50k n100k; do
  i=$((i+1))
  "$ART/gowriter-bench" -srcfile "$SNAPDIR/$label.gx" -out "$SNAPDIR" \
    -session 1 -document 9002 -tree $((94000+i)) -snapshot $((95000+i)) -version 1 >/dev/null || exit 1
  SNAP[$label]="$SNAPDIR/snapshot-$((95000+i)).bin"
  [ -f "${SNAP[$label]}" ] || { echo "[error] $label 快照生成失败"; exit 1; }
done
# 边界快照：空源码 + 4000 层深链
# 注意：SnapshotValidator 硬上限 4096 层（其 dfs 也是递归），故取 4000 层——
# 这是合法快照能达到的接近最深场景，验证 toCompact 迭代遍历在边界内正确。
"$ART/gowriter-bench" -src '' -out "$ART/compact-edge-snaps" \
  -session 1 -document 97000 -tree 97010 -snapshot 97011 -version 1 >/dev/null || exit 1
EMPTY_SNAP="$ART/compact-edge-snaps/snapshot-97011.bin"
DEPTH=4000
"$ART/deepchain" -depth "$DEPTH" -out "$ART/compact-edge-snaps" \
  -snapshot 97001 -document 97002 >/dev/null || exit 1
DEEP_SNAP="$ART/compact-edge-snaps/snapshot-97001.bin"
[ -f "$EMPTY_SNAP" ] && [ -f "$DEEP_SNAP" ] || { echo "[error] 边界快照生成失败"; exit 1; }

echo "===== 2. 编译主代码 ====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/compact-main-build.log" 2>&1 || { tail -40 "$ART/compact-main-build.log"; exit 1; }
tail -1 "$ART/compact-main-build.log"

echo "===== 3. 编译测试（含 stub）====="
mkdir -p "$OUT/btest"
if ! "$JDK/bin/javac" -cp "$CP:$OUT/main:$KSTD" -d "$OUT/btest" \
  "$HERE/test-stubs/com/intellij/platform/testFramework/teamCity/TeamCityReporter.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/CompactProtocolTest.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/CompactBuildBenchTest.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/CompactEdgeTest.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/HardcutProductionProbeTest.java" 2>&1 | tee "$ART/compact-test-compile.log"; then
  echo "[error] 测试编译失败"; exit 1
fi

# IDEA 平台 JVM 参数（与 run_bugfix_verify.sh 一致）
JAVA_OPTS=(
  -Xmx4g -Xms512m
  -Djava.awt.headless=true
  -Djava.system.class.loader=com.intellij.util.lang.PathClassLoader
  --add-exports=java.desktop/sun.awt=ALL-UNNAMED
  --add-exports=java.desktop/sun.awt.image=ALL-UNNAMED
  --add-exports=java.desktop/sun.font=ALL-UNNAMED
  --add-exports=java.base/sun.nio.fs=ALL-UNNAMED
  --add-opens=java.desktop/sun.awt=ALL-UNNAMED
  --add-opens=java.desktop/java.awt=ALL-UNNAMED
  --add-opens=java.desktop/java.awt.event=ALL-UNNAMED
  --add-opens=java.desktop/javax.swing=ALL-UNNAMED
  --add-opens=java.desktop/javax.swing.text=ALL-UNNAMED
  --add-opens=java.desktop/sun.awt.image=ALL-UNNAMED
)
for m in sun.awt java.awt java.awt.event javax.swing javax.swing.text sun.awt.image sun.nio.fs sun.nio.cs sun.nio.ch \
         java.lang java.lang.reflect java.util java.io java.nio java.util.concurrent java.text java.time \
         java.math java.util.zip java.net java.lang.management javax.security.auth java.security jdk.internal.ref; do
  JAVA_OPTS+=("--add-opens=java.base/$m=ALL-UNNAMED")
done
PLUGINS="$ART/native-plugins"
if [ ! -d "$PLUGINS" ]; then
  mkdir -p "$PLUGINS"
  for d in "$SDK/plugins"/*; do
    [ "$(basename "$d")" = "remotepsi-runtime" ] && continue
    ln -s "$d" "$PLUGINS/$(basename "$d")"
  done
fi
JAVA_OPTS+=(
  -Didea.platform.prefix=Idea
  -Didea.home.path="$SDK"
  -Didea.config.path="$ART/idea-test-config-262"
  -Didea.system.path="$ART/idea-test-system-262"
  -Didea.plugins.path="$PLUGINS"
  -Didea.log.path="$ART/idea-test-log-262"
)
ARGFILE="$OUT/compact-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT/main:$OUT/btest:$KSTD" > "$ARGFILE"

run_case() {
  local cls="$1" snap="$2" label="$3" skip="$4"
  shift 4
  "$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
    -Drpsi.test.snapshot="$snap" \
    -Drpsi.bench.snapshot="$snap" \
    -Drpsi.bench.label="$label" \
    -Drpsi.bench.skipBuild="$skip" \
    "$@" org.junit.runner.JUnitCore "$cls"
}

echo "===== 4. 等价性闸门（紧凑 vs 对象）====="
run_case org.intellij.sdk.language.CompactProtocolTest "${SNAP[tiny]}" tiny false > "$ART/compact-equivalence.log" 2>&1
grep -E '^OK|FAILURES|^[0-9]+\)|Exception|AssertionFailed' "$ART/compact-equivalence.log" | head -20
EQ_FAIL=$(grep -cE 'FAILURES|AssertionFailedError|^[0-9]+\) ' "$ART/compact-equivalence.log")
if [ "$EQ_FAIL" -gt 0 ]; then echo "[fail] 等价性闸门未通过"; tail -40 "$ART/compact-equivalence.log"; exit 1; fi

echo "===== 4b. 边界验证（空文件 + 4000 层深链）====="
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  -Drpsi.edge.empty="$EMPTY_SNAP" \
  -Drpsi.edge.deep="$DEEP_SNAP" \
  -Drpsi.edge.depth="$DEPTH" \
  org.junit.runner.JUnitCore org.intellij.sdk.language.CompactEdgeTest \
  > "$ART/compact-edge.log" 2>&1
grep -E '^OK|FAILURES|^[0-9]+\)|Exception|AssertionFailed|StackOverflow' "$ART/compact-edge.log" | head -20
EDGE_FAIL=$(grep -cE 'FAILURES|AssertionFailedError|^[0-9]+\) ' "$ART/compact-edge.log")
if [ "$EDGE_FAIL" -gt 0 ]; then echo "[fail] 边界验证未通过"; tail -40 "$ART/compact-edge.log"; exit 1; fi

echo "===== 5. 分规模基准 ====="
: > "$ART/compact-bench-results.txt"
for label in tiny n1k n10k n50k n100k; do
  skip=false
  case "$label" in n50k|n100k) skip=true;; esac
  echo "--- $label (skipBuild=$skip) ---"
  run_case org.intellij.sdk.language.CompactBuildBenchTest "${SNAP[$label]}" "$label" "$skip" \
    > "$ART/compact-bench-$label.log" 2>&1
  grep '^BENCH ' "$ART/compact-bench-$label.log" | tee -a "$ART/compact-bench-results.txt"
  tail -3 "$ART/compact-bench-$label.log" | grep -E '^OK|FAILURES' || true
done

echo "===== 6. 汇总 ====="
cat "$ART/compact-bench-results.txt"
