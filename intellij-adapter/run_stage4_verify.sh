#!/usr/bin/env bash
# 评审阶段 4：GX 真实语言接入回归。
#  - gxwriter 用 gxcore.Parse 发布 languageId=6 快照 + AST 期望 JSON；
#  - IDEA 平台测试对拍 GX AST ↔ 原生 PSI 树（nodeId/typeId/name/区间一一对应）；
#  - gxserver Go 测试验证定义/引用/重命名/补全/跨包/泛型/JSX + LSP 对拍。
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
SNAPDIR="$ART/stage4-snaps"
export GOTOOLCHAIN=auto GOSUMDB=sum.golang.org GOPROXY=https://goproxy.cn,direct

for f in "$JDK/bin/java" "$SDK/lib/platform-loader.jar" "$TF_JAR" "$JUNIT"; do
  [ -e "$f" ] || { echo "[error] 缺少依赖: $f"; exit 2; }
done

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}

echo "===== 1. 构建 gxwriter + 生成 GX 快照/AST 期望 ====="
mkdir -p "$SNAPDIR"
(cd "$ROOT/runtime-go" && go build -o "$ART/gxwriter-stage4" ./cmd/gxwriter) || exit 1
GXSRC='package main
func add(a int, b int) int { return a; }
type Point struct { X int; Y int }
func (p Point) Sum() int { return p.X + p.Y; }'
"$ART/gxwriter-stage4" -out "$SNAPDIR" -document 6101 -snapshot 61001 -version 1 \
  -src "$GXSRC" > "$SNAPDIR/gx-expect.json" 2>"$ART/gxwriter-stage4.log" || { cat "$ART/gxwriter-stage4.log"; exit 1; }
SNAP_GX="$SNAPDIR/snapshot-61001.bin"
[ -f "$SNAP_GX" ] && [ -s "$SNAPDIR/gx-expect.json" ] || { echo "[error] GX 快照/期望生成失败"; exit 1; }
python3 -c "import json;d=json.load(open('$SNAPDIR/gx-expect.json'));print('  GX AST: lang=%s nodes=%d root=%s'%(d['languageId'],len(d['nodes']),d['rootNodeId']))"

echo "===== 2. 编译主代码（Kotlin+Java 混编，含新增 GxSemanticService）====="
(cd "$HERE" && bash build_main_kotlin.sh) > "$ART/stage4-main-build.log" 2>&1 || { tail -40 "$ART/stage4-main-build.log"; exit 1; }
tail -1 "$ART/stage4-main-build.log"

echo "===== 3. 编译阶段4测试 ====="
mkdir -p "$OUT/s4test"
if ! "$JDK/bin/javac" -cp "$CP:$OUT/main:$KSTD" -d "$OUT/s4test" \
  "$HERE/test-stubs/com/intellij/platform/testFramework/teamCity/TeamCityReporter.java" \
  "$HERE/src/test/java/org/intellij/sdk/language/GxAstPsiParityTest.java" 2>&1 | tee "$ART/stage4-test-compile.log"; then
  echo "[error] 测试编译失败"; exit 1
fi

echo "===== 4. 跑 IDEA 2026.2 平台对拍 ====="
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
  -Drpsi.gx.snapshot="$SNAP_GX"
  -Drpsi.gx.expect="$SNAPDIR/gx-expect.json"
)
ARGFILE="$OUT/stage4-args.txt"
printf -- '-cp "%s"\n' "$CP:$OUT/main:$OUT/s4test:$KSTD" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore \
  org.intellij.sdk.language.GxAstPsiParityTest > "$ART/stage4-junit.log" 2>&1
echo "===== 5. 平台对拍结果 ====="
grep -E 'GxAstPsiParityTest|Tests run|^OK|FAILURES|^[0-9]+\)|AssertionFailed|ComparisonFailure|IllegalStateException' "$ART/stage4-junit.log" | head -60
FAIL1=$(grep -cE 'AssertionFailedError|ComparisonFailure|There w[as]+ [0-9]+ failure|FAILURES' "$ART/stage4-junit.log")

echo "===== 6. gxserver Go 测试（定义/引用/重命名/补全/跨包/泛型/JSX + LSP 对拍）====="
(cd "$ROOT/runtime-go" && go test ./gx/... ./cmd/gxserver/... 2>&1 | tail -30) | tee "$ART/stage4-go.log"
FAIL2=$(grep -cE '^--- FAIL|^FAIL' "$ART/stage4-go.log")

echo "===== 汇总 ====="
echo "platform failures = $FAIL1 ; go failures = $FAIL2"
exit $((FAIL1 + FAIL2))
