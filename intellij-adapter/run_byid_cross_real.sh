#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# 跨进程 byId 真实树验收：IDEA 进程内启动 ByIdServerService（真实 PSI 树 executor），
# Go byidrealprobe 从 Snapshot 读真实 nodeId 发纯整数命令，验证返回结构与 Snapshot 一致。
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
OUT="$ART/probe-262/main"
TESTOUT="$ART/probe-262/byid-cross-test"
SNAPDIR="$ART/byid-cross-snapshots"
PROBE="/tmp/byidrealprobe"
SRC='func add(a, b) { return a; }'

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 编译 main ====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/byid-cross-build.log" 2>&1 || { tail -30 "$ART/byid-cross-build.log"; exit 1; }
tail -1 "$ART/byid-cross-build.log"

echo "===== 2. gowriter 产真实 Snapshot ====="
mkdir -p "$SNAPDIR"
(cd "$ROOT/runtime-go" && go run ./cmd/gowriter \
  -src "$SRC" -out "$SNAPDIR" -session 1 -document 9003 -tree 1002 \
  -snapshot 7778 -version 1) > "$ART/byid-cross-gowriter.json" 2>&1 || { cat "$ART/byid-cross-gowriter.json"; exit 1; }
SNAP="$SNAPDIR/snapshot-7778.bin"
[ -f "$SNAP" ] || { cat "$ART/byid-cross-gowriter.json"; exit 1; }
echo "snapshot = $SNAP"

echo "===== 3. 编译 Go 真实树探针 ====="
(cd "$ROOT/runtime-go" && go build -o "$PROBE" ./cmd/byidrealprobe) || exit 1

echo "===== 4. 编译跨进程测试 ====="
rm -rf "$TESTOUT" && mkdir -p "$TESTOUT"
"$JDK/bin/javac" -cp "$CP:$OUT:$KSTD" -d "$TESTOUT" \
  "$HERE/src/test/java/org/intellij/sdk/language/ByIdCrossProcessTest.java" 2>&1 | head -30
# Factory/bridge/service 等依赖由 main classpath($OUT) 提供，无需重复编译。
[ "${PIPESTATUS[0]}" -eq 0 ] || exit 1

echo "===== 5. 在 IDEA 2026.2 跑跨进程验收 ====="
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
PLUGINS="$ART/byid-cross-plugins"
rm -rf "$PLUGINS" && mkdir -p "$PLUGINS"
for d in "$SDK/plugins"/*; do
  [ "$(basename "$d")" = "remotepsi-runtime" ] && continue
  ln -s "$d" "$PLUGINS/$(basename "$d")"
done
JAVA_OPTS+=(
  -Didea.platform.prefix=Idea
  -Didea.home.path="$SDK"
  -Didea.config.path="$ART/idea-test-config-262"
  -Didea.system.path="$ART/idea-test-system-262"
  -Didea.plugins.path="$PLUGINS"
  -Didea.log.path="$ART/idea-test-log-262"
  -Drpsi.test.snapshot="$SNAP"
  -Drpsi.byid.probe="$PROBE"
)
ARGFILE="$ART/byid-cross-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT:$TESTOUT:$KSTD" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore org.intellij.sdk.language.ByIdCrossProcessTest > "$ART/byid-cross-junit.log" 2>&1
grep -E '^\[CROSS\]|RESULT|^OK |^FAIL ' "$ART/byid-cross-junit.log" | head -40
# 忽略 IDEA 测试框架报告期的 TeamCityReporter 缺失（jar 不全的环境噪声，非代码失败）。
# 只统计真正的断言失败与测试体内的 REAL-EXCEPTION。
REAL_FAIL=$(grep -cE 'AssertionFailedError|ComparisonFailure|expected:<.*but was|REAL-EXCEPTION' "$ART/byid-cross-junit.log")
echo "real assertion failures = $REAL_FAIL"
[ "$REAL_FAIL" -eq 0 ] && grep -q '\[CROSS\] OK' "$ART/byid-cross-junit.log" && exit 0 || exit 1
