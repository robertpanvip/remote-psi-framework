#!/usr/bin/env bash
# 评审确定性 bug 组回归：P1-1 跨文档快照绑定 / P1-3 Lexer EOF / P1-2 NodeID 契约 / 注册幂等。
# 复用 run_native_ast.sh 的 IDEA 2026.2 环境，生成两个节点数不同的快照驱动错配测试。
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
SDK="$ART/idea-sdk-262"
JDK="$ART/jdk25"
KC="$ART/idea-2026.2-full/plugins/Kotlin/kotlinc/bin/kotlinc"
KSTD="$ART/idea-2026.2-full/plugins/Kotlin/kotlinc/lib/kotlin-stdlib.jar"
TF_JAR="$ART/test-framework-262.8665.258.jar"
TF_CORE="$ART/test-framework-core-262.8665.258.jar"
TF_COMMON="$ART/test-framework-common-262.8665.258.jar"
JETCHECK="$ART/jetCheck-0.2.2.jar"
JUNIT="$ART/junit-4.13.2.jar"
HAMCREST="$ART/hamcrest-core-1.3.jar"
OUT="$ART/probe-262"
SNAPDIR="$ART/bugfix-snaps"
export GOTOOLCHAIN=auto GOSUMDB=sum.golang.org

for f in "$JDK/bin/java" "$SDK/lib/platform-loader.jar" "$TF_JAR" "$JUNIT"; do
  [ -e "$f" ] || { echo "[error] 缺少依赖: $f"; exit 2; }
done

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 生成两个节点数不同的快照 ====="
mkdir -p "$SNAPDIR"
(cd "$ROOT/runtime-go" && go build -o "$ART/gowriter-bugfix" ./cmd/gowriter) || exit 1
# A：参数多、表达式复杂 → 节点数多；documentId=9002 匹配 HardcutProductionProbeTest 的硬编码 DOC
"$ART/gowriter-bugfix" -src 'func alpha(a, b, c) { return a + b + c; }' -out "$SNAPDIR" \
  -session 1 -document 9002 -tree 88002 -snapshot 88003 -version 1 >/dev/null
# B：极简 → 节点数少（仅用于错配测试，docId 任意）
"$ART/gowriter-bugfix" -src 'func f() { return 1; }' -out "$SNAPDIR" \
  -session 1 -document 88011 -tree 88012 -snapshot 88013 -version 1 >/dev/null
SNAP_A="$SNAPDIR/snapshot-88003.bin"
SNAP_B="$SNAPDIR/snapshot-88013.bin"
# C：与 A 同源码（节点数相同）但不同 snapshotId/documentId → 用于换代隔离测试
"$ART/gowriter-bugfix" -src 'func alpha(a, b, c) { return a + b + c; }' -out "$SNAPDIR" \
  -session 1 -document 9022 -tree 88022 -snapshot 88023 -version 2 >/dev/null
SNAP_C="$SNAPDIR/snapshot-88023.bin"
[ -f "$SNAP_A" ] && [ -f "$SNAP_B" ] && [ -f "$SNAP_C" ] || { echo "[error] 快照生成失败"; exit 1; }

echo "===== 2. 编译主代码（Kotlin+Java 混编）====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/bugfix-main-build.log" 2>&1 || { tail -40 "$ART/bugfix-main-build.log"; exit 1; }
tail -1 "$ART/bugfix-main-build.log"

echo "===== 3. 编译回归测试（含 IDEA 2026.2 测试框架缺失类的 no-op stub）====="
mkdir -p "$OUT/btest"
if ! "$JDK/bin/javac" -cp "$CP:$OUT/main:$KSTD" -d "$OUT/btest" \
  "$HERE/test-stubs/com/intellij/platform/testFramework/teamCity/TeamCityReporter.java" \
  "$HERE/src/test/java/dev/remotepsi/psi/SnapshotLatestForTest.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/ProtocolTokenLexerTest.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/NodeIdContractTest.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/ProviderLifecycleTest.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/GenerationIsolationTest.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/HardcutProductionProbeTest.java" 2>&1 | tee "$ART/bugfix-test-compile.log"; then
  echo "[error] 测试编译失败"; exit 1
fi

echo "===== 4. 跑 IDEA 2026.2 平台回归 ====="
cd "$ART"
JAVA_OPTS=(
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
  -Drpsi.test.snapshot="$SNAP_A"
  -Drpsi.test.snapshot.other="$SNAP_B"
  -Drpsi.test.snapshot.gen2="$SNAP_C"
)
ARGFILE="$OUT/bugfix-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT/main:$OUT/btest:$KSTD" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore \
  dev.remotepsi.reader.SnapshotLatestForTest \
  org.intellij.sdk.language.ProtocolTokenLexerTest \
  org.intellij.sdk.language.NodeIdContractTest \
  org.intellij.sdk.language.ProviderLifecycleTest \
  org.intellij.sdk.language.GenerationIsolationTest \
  org.intellij.sdk.language.HardcutProductionProbeTest > "$ART/bugfix-junit.log" 2>&1
echo "===== 5. 结果摘要 ====="
grep -E 'Tests run|^OK|FAILURES|^[0-9]+\)|AssertionFailed|ComparisonFailure|Exception|IllegalStateException' "$ART/bugfix-junit.log" | head -80
REAL_FAIL=$(grep -cE 'AssertionFailedError|ComparisonFailure|There w[as]+ [0-9]+ failure|FAILURES' "$ART/bugfix-junit.log")
echo "real failures marker = $REAL_FAIL"
tail -5 "$ART/bugfix-junit.log"
exit $REAL_FAIL
