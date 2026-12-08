#!/usr/bin/env bash
# 阶段 1 验收（docs/18）：Go emitbuild 协议 → 生产版通用建树 → 原生 PSI → byId 可查。
# 复用 run_semantic_poc.sh 的 IDEA 2026.2 测试环境，但只跑 NativeAstBuilderProbeTest。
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
PROTO="$ART/native-ast-protocol.txt"
SRC="${1:-foo=bar
bar=foo
baz=qux}"

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. Go emitbuild 产构建协议 ====="
(cd "$ROOT/runtime-go" && go run ./cmd/emitbuild "$SRC") > "$PROTO" || exit 1
head -12 "$PROTO"

echo "===== 2a. 编译 main Kotlin（nativeast + byId 链）到 ctest ====="
mkdir -p "$OUT/ctest"
JAVA_HOME="$JDK" "$KC" -jvm-target 21 -cp "$CP" -d "$OUT/ctest" \
  "$HERE"/src/main/kotlin/dev/remotepsi/nativeast/*.kt \
  "$HERE"/src/main/kotlin/dev/remotepsi/psi/ByIdCommandServer.kt \
  "$HERE"/src/main/kotlin/dev/remotepsi/psi/ByidTreeService.kt \
  "$HERE"/src/main/kotlin/org/intellij/sdk/language/semantic/PsiHandleRegistry.kt \
  "$HERE"/src/main/kotlin/org/intellij/sdk/language/semantic/PsiByIdService.kt \
  "$HERE"/src/main/kotlin/org/intellij/sdk/language/semantic/RealPsiByIdExecutor.kt 2>&1 | head -50
[ "${PIPESTATUS[0]}" -eq 0 ] || exit 1

echo "===== 2b. 编译探针测试 ====="
"$JDK/bin/javac" -cp "$CP:$OUT/ctest:$KSTD" -d "$OUT/ctest" \
  "$HERE/src/test/java/org/intellij/sdk/language/NativeAstBuilderProbeTest.java" 2>&1 | head -40
[ "${PIPESTATUS[0]}" -eq 0 ] || exit 1

echo "===== 3. 在 IDEA 2026.2 跑探针 ====="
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
JAVA_OPTS+=(
  -Didea.platform.prefix=Idea
  -Didea.home.path="$SDK"
  -Didea.config.path="$ART/idea-test-config-262"
  -Didea.system.path="$ART/idea-test-system-262"
  -Didea.plugins.path="$SDK/plugins"
  -Didea.log.path="$ART/idea-test-log-262"
  -Drpsi.native.build.protocol="$PROTO"
)
ARGFILE="$OUT/native-ast-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT/ctest:$KSTD" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore org.intellij.sdk.language.NativeAstBuilderProbeTest > "$ART/native-ast-junit.log" 2>&1
grep -E '\[NATIVE-AST\]|AssertionFailed|ComparisonFailure|FAILURES|Tests run|OK \(|Time:|^[0-9]+\)|SEVERE|Exception' "$ART/native-ast-junit.log" | head -80
REAL_FAIL=$(grep -cE 'AssertionFailedError|ComparisonFailure|expected:<.*but was' "$ART/native-ast-junit.log")
echo "real assertion failures = $REAL_FAIL"
exit $REAL_FAIL
