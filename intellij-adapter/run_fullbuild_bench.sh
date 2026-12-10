#!/usr/bin/env bash
# 阶段 4 建树基准：同一份源码，原生 IDEA Parser vs Go Parser + PsiBuilder 完整建树耗时。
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
SNAPDIR="$ART/fullbuild-bench-snaps"
export GOTOOLCHAIN=auto GOSUMDB=sum.golang.org GOPROXY=https://goproxy.cn,direct

for f in "$JDK/bin/java" "$SDK/lib/platform-loader.jar" "$TF_JAR" "$JUNIT"; do
  [ -e "$f" ] || { echo "[error] 缺少依赖: $f"; exit 2; }
done
EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 构建 simplewriter + 生成同源码快照 ====="
mkdir -p "$SNAPDIR"
(cd "$ROOT/runtime-go" && go build -o "$ART/simplewriter-stage4" ./cmd/simplewriter) || exit 1
python3 - "$SNAPDIR" <<'PY'
import sys, os
d = sys.argv[1]
for label, n in [("s100", 100), ("s1k", 1000)]:
    with open(os.path.join(d, label + ".props"), "w") as f:
        for i in range(n):
            m = i % 5
            if m == 0: f.write("key%d=value%d\n" % (i, i))
            elif m == 1: f.write("# comment %d\n" % i)
            elif m == 2: f.write("name.%d = hello world %d\n" % (i, i))
            elif m == 3: f.write("\n")
            else: f.write("standalone%d\n" % i)
PY
declare -A SNAP
i=0
for label in s100 s1k; do
  i=$((i+1))
  "$ART/simplewriter-stage4" -srcfile "$SNAPDIR/$label.props" -out "$SNAPDIR" \
    -document 9600$i -snapshot 9600$i -version 1 | sed 's/^/  /'
  SNAP[$label]="$SNAPDIR/snapshot-9600$i.bin"
  [ -f "${SNAP[$label]}" ] || { echo "[error] $label 快照生成失败"; exit 1; }
done

echo "===== 2. 编译主代码 ====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/fullbuild-main-build.log" 2>&1 || { tail -30 "$ART/fullbuild-main-build.log"; exit 1; }
tail -1 "$ART/fullbuild-main-build.log"

echo "===== 3. 编译基准测试 ====="
mkdir -p "$OUT/cbtest"
if ! "$JDK/bin/javac" -cp "$CP:$OUT/main:$KSTD" -d "$OUT/cbtest" \
  "$HERE/test-stubs/com/intellij/platform/testFramework/teamCity/TeamCityReporter.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/SimpleMinDefinition.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/SimpleLanguage.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/SimpleLexer.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/SimpleLexerAdapter.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/SimpleParser.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/psi/SimpleTypes.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/psi/SimpleTokenType.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/psi/SimpleElementType.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/psi/SimpleTokenSets.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/FullBuildCompareBenchTest.java" 2>&1 | tee "$ART/fullbuild-test-compile.log"; then
  echo "[error] 测试编译失败"; exit 1
fi

echo "===== 4. 运行同源码完整建树对比 ====="
cd "$ART"
JAVA_OPTS=(
  -Xmx4g -Xms512m -Djava.awt.headless=true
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
JAVA_OPTS+=(
  -Didea.platform.prefix=Idea
  -Didea.home.path="$SDK"
  -Didea.config.path="$ART/idea-test-config-262"
  -Didea.system.path="$ART/idea-test-system-262"
  -Didea.plugins.path="$PLUGINS"
  -Didea.log.path="$ART/idea-test-log-262"
)
ARGFILE="$OUT/fullbuild-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT/main:$OUT/cbtest:$KSTD" > "$ARGFILE"

run_case() {
  local snap="$1" label="$2" lines="$3"
  "$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
    -Drpsi.compare.snapshot="$snap" -Drpsi.compare.label="$label" -Drpsi.compare.lines="$lines" \
    org.junit.runner.JUnitCore org.intellij.sdk.language.FullBuildCompareBenchTest 2>&1 \
    | grep -E 'BENCH_CMP|^OK|FAILURES|^[0-9]+\)|Exception' | head -10
}
echo "--- s100 (100 lines) ---"
run_case "${SNAP[s100]}" s100 100
echo "--- s1k (1000 lines) ---"
run_case "${SNAP[s1k]}" s1k 1000
