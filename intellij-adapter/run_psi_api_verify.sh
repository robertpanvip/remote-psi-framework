#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# PSI API 覆盖矩阵补齐验收（docs/20 §9 批次 1–5）：
#   - PsiApiAlignmentTest：Simple 原生树，批次1-3 + 批次4-5 非 typeId 方法对拍
#   - PsiApiTypeFilterTest：生产 Snapshot 树，按数字 typeId 的过滤/关系方法
# 同时产出 protocol（Simple 树）与 Snapshot（生产树）。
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
TESTOUT="$ART/probe-262/psi-api-test"
PROTO="$ART/psi-api-protocol.txt"
SNAPDIR="$ART/psi-api-snapshots"
TESTS="org.intellij.sdk.language.PsiApiAlignmentTest org.intellij.sdk.language.PsiApiTypeFilterTest"

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 编译 main（含全部 byId 补齐）====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/psi-api-build.log" 2>&1 || { tail -30 "$ART/psi-api-build.log"; exit 1; }
tail -1 "$ART/psi-api-build.log"

echo "===== 2. Go emit protocol（Simple 树，bar 被引用）====="
SRC='foo=bar
bar=foo
baz=qux'
(cd "$ROOT/runtime-go" && go run ./cmd/emitbuild "$SRC") > "$PROTO" || exit 1

echo "===== 3. gowriter 产生产 Snapshot（typeId 过滤）====="
mkdir -p "$SNAPDIR"
(cd "$ROOT/runtime-go" && go run ./cmd/gowriter \
  -src 'func add(a, b) { return a; }' -out "$SNAPDIR" -session 1 -document 9007 -tree 1007 \
  -snapshot 8888 -version 1) > "$ART/psi-api-gowriter.json" 2>&1 || { cat "$ART/psi-api-gowriter.json"; exit 1; }
SNAP=$(grep -oE '"snapshotPath": "[^"]+"' "$ART/psi-api-gowriter.json" | head -1 | sed 's/.*"snapshotPath": "//;s/"//')
[ -z "$SNAP" ] && SNAP="$SNAPDIR/snapshot-8888.bin"
[ -f "$SNAP" ] || { cat "$ART/psi-api-gowriter.json"; exit 1; }
echo "snapshot = $SNAP"

echo "===== 4. 编译对齐测试 ====="
rm -rf "$TESTOUT" && mkdir -p "$TESTOUT"
"$JDK/bin/javac" -cp "$CP:$OUT:$KSTD" -d "$TESTOUT" \
  "$HERE"/src/test/java/org/intellij/sdk/language/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/semantic/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/psi/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/toml/*.java 2>&1 | head -40
[ "${PIPESTATUS[0]}" -eq 0 ] || exit 1

echo "===== 5. 在 IDEA 2026.2 跑对齐测试 ====="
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
PLUGINS="$ART/psi-api-plugins"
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
  -Drpsi.test.snapshot="$SNAP"
)
ARGFILE="$ART/psi-api-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT:$TESTOUT:$KSTD" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore $TESTS > "$ART/psi-api-junit.log" 2>&1
grep -E '\[ALIGN\]|\[TYPEFILTER\]|Tests run|OK \(|FAILURES|TIME|^[0-9]+\)' "$ART/psi-api-junit.log" | head -60
# 判定：忽略 IDEA 报告期 TeamCityReporter 缺失噪声（jar 不全，非代码失败），
# 只数真实断言失败；并要求 5 个测试方法全部打印 OK 标记（4 ALIGN + 1 TYPEFILTER）。
REAL_FAIL=$(grep -cE 'AssertionFailedError|ComparisonFailure|expected:<.*but was|REAL-EXCEPTION' "$ART/psi-api-junit.log")
ALIGN_OK=$(grep -c '\[ALIGN\] OK' "$ART/psi-api-junit.log")
TYPE_OK=$(grep -c '\[TYPEFILTER\] OK' "$ART/psi-api-junit.log")
echo "real assertion failures = $REAL_FAIL, ALIGN OK = $ALIGN_OK, TYPEFILTER OK = $TYPE_OK"
[ "$REAL_FAIL" -eq 0 ] && [ "$ALIGN_OK" -ge 4 ] && [ "$TYPE_OK" -ge 1 ] && exit 0 || exit 1
