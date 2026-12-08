#!/usr/bin/env bash
# research/pk-builder-native-ast 语义生态端到端 PoC：
#   Go 解析源码 -> 原生 AST -> 具体 PSI 类 -> Rename/Goto/Ref/Folding/Annotator/FindUsages
# 用法: ./run_semantic_poc.sh ['foo=bar\nbar=foo\nbaz=qux']
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
SDK="$ART/idea-sdk-262"
JDK="$ART/jdk25"
TF_JAR="$ART/test-framework-262.8665.258.jar"
TF_CORE="$ART/test-framework-core-262.8665.258.jar"
TF_COMMON="$ART/test-framework-common-262.8665.258.jar"
JETCHECK="$ART/jetCheck-0.2.2.jar"
JUNIT="$ART/junit-4.13.2.jar"
HAMCREST="$ART/hamcrest-core-1.3.jar"
OUT="$ART/probe-262"
PROTO="$ART/pk-semantic-protocol.txt"
SRC="${1:-foo=bar
bar=foo
baz=qux}"
TEST_CLASSES="${PK_POC_TESTS:-org.intellij.sdk.language.SemanticEcosystemTest}"

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. Go emit build protocol ====="
(cd "$ROOT/runtime-go" && go run ./cmd/emitbuild "$SRC") > "$PROTO" || exit 1
head -12 "$PROTO"
BATCH_SRC="$ROOT/testdata/parity/simple-cases.txt"
BATCH_N="${PK_POC_BATCH_N:-30}"
head -n "$BATCH_N" "$BATCH_SRC" > /tmp/poc-batch.txt
(cd "$ROOT/runtime-go" && go run ./cmd/emitbuild --batch /tmp/poc-batch.txt) > /tmp/poc-batch-protocol.txt || exit 1
echo "batch cases=$(grep -c '^BEGIN' /tmp/poc-batch-protocol.txt)"

echo "===== 2a. compile Kotlin (byId 链服务端已全面 Kotlin 化) ====="
KC="$ART/idea-2026.2-full/plugins/Kotlin/kotlinc/bin/kotlinc"
KOTLIN_STDLIB=$(ls "$ART/idea-2026.2-full/plugins/Kotlin/kotlinc/lib"/kotlin-stdlib.jar 2>/dev/null | head -1)
mkdir -p "$OUT/ctest"
JAVA_HOME="$JDK" "$KC" -jvm-target 21 -cp "$CP:$OUT/cmain" -d "$OUT/ctest" \
  "$HERE"/src/main/kotlin/dev/remotepsi/psi/ByIdCommandServer.kt \
  "$HERE"/src/main/kotlin/dev/remotepsi/psi/ByidTreeService.kt \
  "$HERE"/src/main/kotlin/org/intellij/sdk/language/semantic/PsiHandleRegistry.kt \
  "$HERE"/src/main/kotlin/org/intellij/sdk/language/semantic/PsiByIdService.kt \
  "$HERE"/src/main/kotlin/org/intellij/sdk/language/semantic/RealPsiByIdExecutor.kt 2>&1 | head -40
[ "${PIPESTATUS[0]}" -eq 0 ] || exit 1

echo "===== 2b. compile Java tests against Kotlin classes ====="
"$JDK/bin/javac" -cp "$CP:$OUT/cmain:$OUT/ctest:$KOTLIN_STDLIB" -d "$OUT/ctest" \
  "$HERE"/src/test/java/org/intellij/sdk/language/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/psi/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/semantic/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/toml/*.java 2>&1 | head -40 || exit 1

echo "===== 3. run PoC on IDEA 2026.2 ====="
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
ARGFILE="$OUT/pk-poc-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT/cmain:$OUT/ctest:$KOTLIN_STDLIB" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore $TEST_CLASSES > "$ART/pk-poc-junit.log" 2>&1
  grep -E '\[SEM\]|PK-POC|AssertionFailed|FAILURES|Tests run|OK \(|Time:|^[0-9]+\)|SEVERE' "$ART/pk-poc-junit.log" | head -80
  echo "--- real assertion failures (excluding TeamCityReporter env noise) ---"
  REAL_FAIL=$(grep -cE 'AssertionFailedError|ComparisonFailure|expected:<.*but was' "$ART/pk-poc-junit.log")
  echo "real assertion failures = $REAL_FAIL"
  echo "--- failure detail (head) ---"
  sed -n '/^1)/,/^$/p' "$ART/pk-poc-junit.log" | head -12
