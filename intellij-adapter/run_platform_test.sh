#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Phase 4 真实 IntelliJ Platform 集成测试 runner。
#
# 用真实 ideaIC 2023.3.8 启动 Application + Project + PsiManagerImpl，
# 验证 Remote PSI 在真实平台工具（PsiTreeUtil/PsiElementVisitor/PsiManager）下可消费。
# 不使用 mock PSI。
#
# 关键环境要求（实测发现，缺一不可）：
#   - Java 17 目标字节码 + 全套 --add-opens/--add-exports（IDEA 2023.3 为 Java 17 设计）
#   - -Djava.system.class.loader=com.intellij.util.lang.PathClassLoader
#   - -Didea.platform.prefix=Idea
#   - 测试 class 必须打成 JAR 加入 classpath（IDEA PathClassLoader 无法从裸目录加载 $N 内部类）
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
CPDIR="$ART/idea-sdk-cp"
OUT="$HERE/out"

if [ ! -d "$CPDIR/lib" ] || [ "$(ls "$CPDIR/lib"/*.jar 2>/dev/null | wc -l)" -lt 5 ]; then
  echo "[error] IntelliJ SDK 未就绪。先运行 integration/fetch_idea_sdk.py 并解压 lib/*.jar 到 $CPDIR/lib"
  exit 2
fi

KOTLIN_JARS=$(ls "$CPDIR/plugins/Kotlin/kotlinc/lib"/*.jar 2>/dev/null | grep -E "kotlin-stdlib|kotlin-reflect" | tr '\n' ':')
CP=$(ls "$CPDIR/lib"/*.jar | tr '\n' ':')${KOTLIN_JARS}

echo "===== [0/4] 生成 v2 快照（协议 v2 后 v1 文件会被 reader 拒绝）====="
SNAP_DIR="$ROOT/integration/snapshots"
mkdir -p "$SNAP_DIR"
(cd "$ROOT/runtime-go" && go build -o "$ROOT/integration/gowriter" ./cmd/gowriter)
"$ROOT/integration/gowriter" -src 'func 加法(甲, 乙) { return 甲; }' -out "$SNAP_DIR" \
  -session 1 -document 100 -tree 1001 -snapshot 5001 -version 1 >/dev/null
"$ROOT/integration/gowriter" -src 'func 加法(甲, 乙) { return 甲 + 乙; }' -out "$SNAP_DIR" \
  -session 1 -document 200 -tree 2001 -snapshot 5002 -version 1 >/dev/null

# Phase 8：8 个不同 Snapshot 供多文件并发隔离压测。
PHASE8_SNAPS=""
PHASE8_IDX=0
for NAME in 甲 乙 丙 丁 戊 己 庚 辛; do
  SID=$((6101 + PHASE8_IDX))
  "$ROOT/integration/gowriter" -src "func $NAME(甲, 乙) { return 甲; }" -out "$SNAP_DIR" \
    -session 1 -document "$((300 + PHASE8_IDX))" -tree "$((3001 + PHASE8_IDX))" \
    -snapshot "$SID" -version 1 >/dev/null
  PHASE8_SNAPS="$PHASE8_SNAPS$SNAP_DIR/snapshot-$SID.bin,"
  PHASE8_IDX=$((PHASE8_IDX + 1))
done
PHASE8_SNAPS="${PHASE8_SNAPS%,}"

echo "===== [1/4] 编译适配层 + 测试 ====="
rm -rf "$OUT" && mkdir -p "$OUT/test"
if ! javac -cp "$CP" -d "$OUT" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java" \
  "$HERE"/src/main/java/dev/remotepsi/psi/*.java >"$OUT/compile-main.log" 2>&1; then
  cat "$OUT/compile-main.log"; echo "[error] 适配层编译失败"; exit 3
fi
grep -vE "deprecated|Recompile" "$OUT/compile-main.log" || true
if ! javac -cp "$CP:$OUT" -d "$OUT/test" "$HERE"/src/test/java/dev/remotepsi/psi/*.java \
  >"$OUT/compile-test.log" 2>&1; then
  cat "$OUT/compile-test.log"; echo "[error] 测试编译失败"; exit 3
fi
grep -vE "deprecated|removal|warning:|^\s+\^|public class" "$OUT/compile-test.log" || true

echo "===== [2/4] 打 JAR（IDEA PathClassLoader 要求）====="
ADAPTER_JAR="$OUT/remotepsi-adapter.jar"
TEST_JAR="$OUT/remotepsi-tests.jar"
(cd "$OUT" && jar cf "$ADAPTER_JAR" dev)
(cd "$OUT/test" && jar cf "$TEST_JAR" dev)

echo "===== [2.5/4] 生成并加载真实插件描述符 ====="
PLUGIN_ROOT="$ART/remotepsi-plugins/remotepsi-runtime/lib"
rm -rf "${PLUGIN_ROOT%/lib}"
mkdir -p "$PLUGIN_ROOT"
cp -r "$HERE/src/main/resources/META-INF" "$OUT/"
(cd "$OUT" && jar cf "$PLUGIN_ROOT/remotepsi-runtime.jar" dev META-INF/plugin.xml)

echo "===== [3/4] 启动真实 IntelliJ Platform 测试 ====="
cd "$ART"
java -Djava.awt.headless=true \
  -Djava.system.class.loader=com.intellij.util.lang.PathClassLoader \
  --add-exports=java.desktop/sun.awt=ALL-UNNAMED \
  --add-exports=java.desktop/sun.awt.image=ALL-UNNAMED \
  --add-exports=java.desktop/sun.font=ALL-UNNAMED \
  --add-opens=java.desktop/sun.awt=ALL-UNNAMED \
  --add-opens=java.desktop/java.awt=ALL-UNNAMED \
  --add-opens=java.desktop/java.awt.event=ALL-UNNAMED \
  --add-opens=java.desktop/javax.swing=ALL-UNNAMED \
  --add-opens=java.desktop/javax.swing.text=ALL-UNNAMED \
  --add-opens=java.desktop/sun.awt.image=ALL-UNNAMED \
  --add-opens=java.base/java.lang=ALL-UNNAMED \
  --add-opens=java.base/java.lang.reflect=ALL-UNNAMED \
  --add-opens=java.base/java.util=ALL-UNNAMED \
  --add-opens=java.base/java.io=ALL-UNNAMED \
  --add-opens=java.base/java.nio=ALL-UNNAMED \
  -Didea.platform.prefix=Idea \
  -Didea.home.path="$ART/idea-sdk" \
  -Didea.config.path="$ART/idea-test-config" \
  -Didea.system.path="$ART/idea-test-system" \
  -Didea.plugins.path="$ART/remotepsi-plugins" \
  -Didea.log.path="$ART/idea-test-log" \
  -Dremote.psi.snapshot="$ROOT/integration/snapshots/snapshot-5001.bin" \
  -Dremote.psi.phase8.snapshots="$PHASE8_SNAPS" \
  -cp "$CP:$ADAPTER_JAR:$TEST_JAR" \
  org.junit.runner.JUnitCore dev.remotepsi.psi.RemotePsiPlatformTest dev.remotepsi.psi.DocumentWriteTest dev.remotepsi.psi.VfsPluginTest dev.remotepsi.psi.Phase8ConcurrencyTest dev.remotepsi.psi.PsiFeaturesTest

echo "===== [4/4] 完成 ====="
