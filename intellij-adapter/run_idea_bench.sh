#!/usr/bin/env bash
# 运行 IDEA 原生 Simple Language PSI 解析 benchmark（官方 lexer/parser，真实 IDEA 2026.2）。
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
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

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== compile bench ====="
"$JDK/bin/javac" -cp "$CP:$OUT/cmain" -d "$OUT/ctest" \
  "$HERE"/src/test/java/org/intellij/sdk/language/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/psi/*.java 2>&1 | head -20

echo "===== run IDEA bench ====="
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
         java.math java.util.zip java.net java.lang.management javax.security.auth java.security; do
  JAVA_OPTS+=("--add-opens=java.base/$m=ALL-UNNAMED")
done
JAVA_OPTS+=(
  -Didea.platform.prefix=Idea
  -Didea.home.path="$SDK"
  -Didea.config.path="$ART/idea-test-config-262"
  -Didea.system.path="$ART/idea-test-system-262"
  -Didea.plugins.path="$SDK/plugins"
  -Didea.log.path="$ART/idea-test-log-262"
)
ARGFILE="$OUT/bench-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT/cmain:$OUT/ctest" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore org.intellij.sdk.language.SimpleParsingBenchTest 2>&1 | grep -E "BENCH|OK \(|FAILURES|Tests run|^[0-9]+\)" | head -30
