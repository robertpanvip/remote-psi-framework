#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# 引用倒排索引优化验收（docs/17 §22）：
#   - 编译 Kotlin 主代码（PsiByIdService 懒建倒排索引）
#   - Go emit 多引用 Simple 源码 protocol（bar 被多处引用、foo 被引用、qux 无引用）
#   - RefIndexEquivalenceTest：对每个 id 对拍 索引版 getReferencesById vs 原始扫描版
#     结果数量与顺序必须完全一致；并覆盖 NULL/越界 id、懒建幂等性
# 退出码即结果（pass=0 / fail=非0），可接 CI。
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
TESTOUT="$ART/probe-262/refindex-test"
PROTO="$ART/refindex-protocol.txt"
TESTS="org.intellij.sdk.language.RefIndexEquivalenceTest"

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 编译 main（含引用倒排索引）====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/refindex-build.log" 2>&1 || { tail -30 "$ART/refindex-build.log"; exit 1; }
tail -1 "$ART/refindex-build.log"

echo "===== 2. Go emit 多引用 protocol ====="
# bar 被 foo/qux 两处引用；foo 被 bar 引用；lonely 无引用。覆盖多命中/单命中/零命中。
SRC='foo=bar
bar=foo
qux=bar
lonely=zzz'
(cd "$ROOT/runtime-go" && go run ./cmd/emitbuild "$SRC") > "$PROTO" || exit 1
echo "protocol bytes: $(wc -c < "$PROTO")"

echo "===== 3. 编译等价性测试 ====="
rm -rf "$TESTOUT" && mkdir -p "$TESTOUT"
"$JDK/bin/javac" -cp "$CP:$OUT:$KSTD" -d "$TESTOUT" \
  "$HERE"/src/test/java/org/intellij/sdk/language/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/semantic/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/psi/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/toml/*.java 2>&1 | head -40
[ "${PIPESTATUS[0]}" -eq 0 ] || exit 1

echo "===== 4. 在 IDEA 2026.2 跑等价性测试 ====="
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
  --add-opens=java.desktop/sun.awt.image=ALL-UNNAMED
)
for m in sun.awt java.awt java.awt.event javax.swing javax.swing.text sun.awt.image sun.nio.fs sun.nio.cs sun.nio.ch \
         java.lang java.lang.reflect java.util java.io java.nio java.util.concurrent java.text java.time \
         java.math java.util.zip java.net java.lang.management javax.security.auth java.security jdk.internal.ref; do
  JAVA_OPTS+=("--add-opens=java.base/$m=ALL-UNNAMED")
done
PLUGINS="$ART/refindex-plugins"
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
  -Drpsi.native.build.protocol="$PROTO"
)
ARGFILE="$ART/refindex-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT:$TESTOUT:$KSTD" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore $TESTS > "$ART/refindex-junit.log" 2>&1
grep -E '\[REFIDX\]|Tests run|OK \(|FAILURES|TIME|^[0-9]+\)' "$ART/refindex-junit.log" | head -40
REAL_FAIL=$(grep -cE 'AssertionFailedError|ComparisonFailure|expected:<.*but was' "$ART/refindex-junit.log")
REFIDX_OK=$(grep -c '\[REFIDX\] OK' "$ART/refindex-junit.log")
echo "real assertion failures = $REAL_FAIL, REFIDX OK markers = $REFIDX_OK"
[ "$REAL_FAIL" -eq 0 ] && [ "$REFIDX_OK" -ge 3 ] && grep -q '\[REFIDX\] perf:' "$ART/refindex-junit.log" && exit 0 || exit 1
