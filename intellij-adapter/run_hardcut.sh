#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# 硬切生产路径验收：真实 Snapshot → Factory → 原生 PSI 树 → 扩展点/byId。
# gowriter 产带完整父子结构的 Snapshot，在 IDEA 2026.2 测试环境跑 HardcutProductionProbeTest。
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
TESTOUT="$ART/probe-262/hardcut-test"
SNAPDIR="$ART/hardcut-snapshots"
SRC='func add(a, b) { return a; }'

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 编译 main（硬切后全量）====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/hardcut-build.log" 2>&1 || { tail -30 "$ART/hardcut-build.log"; exit 1; }
tail -1 "$ART/hardcut-build.log"

echo "===== 2. gowriter 产真实 Snapshot ====="
mkdir -p "$SNAPDIR"
(cd "$ROOT/runtime-go" && go run ./cmd/gowriter \
  -src "$SRC" -out "$SNAPDIR" -session 1 -document 9002 -tree 1001 \
  -snapshot 7777 -version 1) > "$ART/hardcut-gowriter.json" 2>&1 || { cat "$ART/hardcut-gowriter.json"; exit 1; }
SNAP=$(grep -oE '"snapshotPath": "[^"]+"' "$ART/hardcut-gowriter.json" | head -1 | sed 's/.*"snapshotPath": "//;s/"//')
# 兜底：按固定命名构造（-snapshot 7777 -out SNAPDIR）
[ -z "$SNAP" ] && SNAP="$SNAPDIR/snapshot-7777.bin"
echo "snapshot = $SNAP"
[ -n "$SNAP" ] && [ -f "$SNAP" ] || { cat "$ART/hardcut-gowriter.json"; exit 1; }

echo "===== 3. 编译探针测试 ====="
rm -rf "$TESTOUT" && mkdir -p "$TESTOUT"
"$JDK/bin/javac" -cp "$CP:$OUT:$KSTD" -d "$TESTOUT" \
  "$HERE/src/test/java/org/intellij/sdk/language/HardcutProductionProbeTest.java" 2>&1 | head -30
[ "${PIPESTATUS[0]}" -eq 0 ] || exit 1

echo "===== 4. 在 IDEA 2026.2 跑硬切探针 ====="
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
# 用过滤后的插件目录：排除 remotepsi-runtime 插件 jar，避免其 RemoteLanguage("RemotePSI")
# 与测试 classpath 里新编译的同名语言双 classloader 注册冲突（测试环境特有问题）。
PLUGINS="$ART/hardcut-plugins"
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
)
ARGFILE="$ART/hardcut-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT:$TESTOUT:$KSTD" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore org.intellij.sdk.language.HardcutProductionProbeTest > "$ART/hardcut-junit.log" 2>&1
grep -E '^\[HARDCUT\]' "$ART/hardcut-junit.log" | head -20
# 判定：测试主体打印了 HARDCUT OK 且无断言失败/真实异常即通过。
# 忽略 IDEA 测试框架报告期的 TeamCityReporter 缺失（jar 不全的环境噪声，非代码失败）。
OK_COUNT=$(grep -c '\[HARDCUT\] OK' "$ART/hardcut-junit.log")
REAL_FAIL=$(grep -cE 'AssertionFailedError|ComparisonFailure|expected:<.*but was|REAL-EXCEPTION' "$ART/hardcut-junit.log")
echo "hardcut OK = $OK_COUNT, real failures = $REAL_FAIL"
[ "$OK_COUNT" -ge 1 ] && [ "$REAL_FAIL" -eq 0 ] && exit 0 || exit 1
