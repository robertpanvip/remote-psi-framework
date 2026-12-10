#!/usr/bin/env bash
# 评审阶段 3 回归：原生 AST 换代会话（真实增量编辑）。
# 复用 run_native_ast.sh / run_bugfix_verify.sh 的 IDEA 2026.2 环境。
# 生成同一文档（docId=9000）v1/v2/v3 多版本快照，驱动换代会话的：
#   初始绑定 / 编辑换代 / 乱序丢弃 / 快速连续编辑 / 撤销重做 / 只读模式 / 语义版本校验。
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
SNAPDIR="$ART/stage3-snaps"
export GOTOOLCHAIN=auto GOSUMDB=sum.golang.org

for f in "$JDK/bin/java" "$SDK/lib/platform-loader.jar" "$TF_JAR" "$JUNIT"; do
  [ -e "$f" ] || { echo "[error] 缺少依赖: $f"; exit 2; }
done

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 生成 docId=9000 的 v1/v2/v3 多版本快照 ====="
mkdir -p "$SNAPDIR"
(cd "$ROOT/runtime-go" && go build -o "$ART/gowriter-stage3" ./cmd/gowriter) || exit 1
"$ART/gowriter-stage3" -src 'func add(a, b) { return a; }' -out "$SNAPDIR" \
  -session 9 -document 9000 -tree 9001 -snapshot 9001 -version 1 >/dev/null
"$ART/gowriter-stage3" -src 'func sum(m, n) { return m; }' -out "$SNAPDIR" \
  -session 9 -document 9000 -tree 9001 -snapshot 9002 -version 2 >/dev/null
"$ART/gowriter-stage3" -src 'func v3 text here(x) { return x; }' -out "$SNAPDIR" \
  -session 9 -document 9000 -tree 9001 -snapshot 9003 -version 3 >/dev/null
# 格式化用例：与 v1 同结构、仅空白不同，nodeId 全部复用（Go 增量解析稳定性）
"$ART/gowriter-stage3" -src 'func add(a,b){return a;}' -out "$SNAPDIR" \
  -session 9 -document 9000 -tree 9001 -snapshot 9004 -version 2 >/dev/null
for n in 9001 9002 9003 9004; do
  [ -f "$SNAPDIR/snapshot-$n.bin" ] || { echo "[error] 快照 $n 生成失败"; exit 1; }
done

echo "===== 2. 编译主代码（Kotlin+Java 混编）====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/stage3-main-build.log" 2>&1 || { tail -60 "$ART/stage3-main-build.log"; exit 1; }
tail -1 "$ART/stage3-main-build.log"

echo "===== 3. 编译阶段 3 测试 ====="
mkdir -p "$OUT/s3test"
if ! "$JDK/bin/javac" -cp "$CP:$OUT/main:$KSTD" -d "$OUT/s3test" \
  "$HERE/test-stubs/com/intellij/platform/testFramework/teamCity/TeamCityReporter.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/NativePsiSessionTest.java" 2>&1 | tee "$ART/stage3-test-compile.log"; then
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
  -Dremote.psi.snapshot.dir="$SNAPDIR"
)
ARGFILE="$OUT/stage3-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT/main:$OUT/s3test:$KSTD" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore \
  org.intellij.sdk.language.NativePsiSessionTest > "$ART/stage3-junit.log" 2>&1
echo "===== 5. 结果摘要 ====="
grep -E 'checks passed|Tests run|^OK|FAILURES|^[0-9]+\)|AssertionFailed|ComparisonFailure|Exception|IllegalStateException|PASS' "$ART/stage3-junit.log" | head -80
REAL_FAIL=$(grep -cE 'AssertionFailedError|ComparisonFailure|There w[as]+ [0-9]+ failure|FAILURES' "$ART/stage3-junit.log")
echo "real failures marker = $REAL_FAIL"
tail -5 "$ART/stage3-junit.log"
exit $REAL_FAIL
