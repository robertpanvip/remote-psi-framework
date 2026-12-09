#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Phase 4 平台测试 runner — IntelliJ IDEA 2026.2 (build 262) + JDK 25。
#
# 与 2023.3 版 (run_platform_test.sh) 的差异（均为实测发现）：
#   - 2026.2 平台 core 仍 major 52，但 analysis/editor 等 jar 为 major 69 (Java 25)，
#     product-info.json 明确 minRequiredJavaVersion=25 → 必须用 JDK 25。
#   - 2026.2 SDK 不再内置 testFramework.jar / junit.jar：
#     testFramework 由 Gradle 插件 testFramework(Platform) 解析，
#     真实坐标 com.jetbrains.intellij.platform:test-framework:262.8665.258，
#     仓库 cache-redirector.jetbrains.com/www.jetbrains.com/intellij-repository/releases。
#     junit 用完整 4.13.2（IDE 内置 junit.jar 缺 org.junit.rules.TestRule）。
#   - PsiManager 新增 3 个抽象方法（CodeInsightContext 重载 x2 + Backgroundable），
#     TestPsiManager 桩已补齐。
#   - JDK25 下 PathClassLoader 需要 --add-opens java.base/sun.nio.fs。
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
SDKCP="$ART/idea-sdk-262"          # 编译/运行 classpath（lib + Kotlin）
SDK="$ART/idea-sdk-262"               # idea.home.path（完整 SDK 树）
JDK="$ART/jdk25"
TF_JAR="$ART/test-framework-262.8665.258.jar"     # 2026.2 真实测试框架
TF_CORE="$ART/test-framework-core-262.8665.258.jar"
TF_COMMON="$ART/test-framework-common-262.8665.258.jar"
JETCHECK="$ART/jetCheck-0.2.2.jar"
JUNIT="$ART/junit-4.13.2.jar"
HAMCREST="$ART/hamcrest-core-1.3.jar"
OUT="$ART/probe-262"
PLUGIN_ROOT="$ART/remotepsi-plugins-262/remotepsi-runtime/lib"
SNAP_DIR="$ROOT/integration/snapshots"

for f in "$JDK/bin/java" "$SDKCP/lib/platform-loader.jar" "$TF_JAR" "$JUNIT"; do
  [ -e "$f" ] || { echo "[error] 缺少依赖: $f"; exit 2; }
done

EXTRA=$(ls "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/assertj-core-*.jar 2>/dev/null | tr '\n' ':')
# 编译用精简 classpath（lib + Kotlin + 测试框架 + 第三方），避免参数过长
CP=$(ls "$SDKCP/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JETCHECK}:${JUNIT}:${HAMCREST}:${EXTRA}
# 运行 classpath 只含 lib + 测试框架（2026.2 bundled 插件由平台从
# idea.home.path/plugins 加载，classpath 扫描反而会因 "Package is not specified" 崩溃）
RUN_CP="${CP}"

PHASE8_SNAPS=$(ls "$SNAP_DIR"/snapshot-61*.bin 2>/dev/null | tr '\n' ',' | sed 's/,$//')

echo "===== [1/4] 生成 v2 快照 ====="
mkdir -p "$SNAP_DIR"
(cd "$ROOT/runtime-go" && go build -o "$ROOT/integration/gowriter" ./cmd/gowriter)
# 真实语义 RPC 端到端测试依赖：编译 semanticserver 供测试类通过反射拉起
(cd "$ROOT/runtime-go" && go build -o "$ART/semanticserver" ./cmd/semanticserver)

# ShmTransportTest 依赖：后台 shmserver 向 /dev/shm arena 持续逐代发布（interval 400ms，
# -continuous 覆盖 IDEA 平台启动时间——启动本身 >> 10s，固定代会在测试运行前发布完）。
# 退出时 trap 清理进程与 arena，保证重复执行可复现。
SHM_ARENA=/dev/shm/remotepsi-platform-$$
# 命令环测试专用 arena（-commands 模式，与 -continuous 自动发布互斥）
SHM_CMD_ARENA=/dev/shm/remotepsi-platform-cmd-$$
(cd "$ROOT/runtime-go" && go build -o "$ART/shmserver" ./cmd/shmserver)
"$ART/shmserver" -arena "$SHM_ARENA" -gens 1 -interval 400 -continuous -slots 64 \
  -snapshot-base 9500 -document 9300 >"$ART/shmserver.log" 2>&1 &
SHM_PID=$!
"$ART/shmserver" -arena "$SHM_CMD_ARENA" -commands -slots 8 -cmd-ring 65536 \
  -snapshot-base 9600 -document 9400 >"$ART/shmserver-cmd.log" 2>&1 &
SHM_CMD_PID=$!
cleanup_shm() {
  kill "$SHM_PID" 2>/dev/null; wait "$SHM_PID" 2>/dev/null
  kill "$SHM_CMD_PID" 2>/dev/null; wait "$SHM_CMD_PID" 2>/dev/null
  rm -f "$SHM_ARENA" "$SHM_CMD_ARENA"
}
trap cleanup_shm EXIT
"$ROOT/integration/gowriter" -src 'func 加法(甲, 乙) { return 甲; }' -out "$SNAP_DIR" \
  -session 1 -document 100 -tree 1001 -snapshot 5001 -version 1 >/dev/null
"$ROOT/integration/gowriter" -src 'func 加法(甲, 乙) { return 甲 + 乙; }' -out "$SNAP_DIR" \
  -session 1 -document 200 -tree 2001 -snapshot 5002 -version 1 >/dev/null
IDX=0
for NAME in 甲 乙 丙 丁 戊 己 庚 辛; do
  SID=$((6101 + IDX))
  "$ROOT/integration/gowriter" -src "func $NAME(甲, 乙) { return 甲; }" -out "$SNAP_DIR" \
    -session 1 -document "$((300 + IDX))" -tree "$((3001 + IDX))" -snapshot "$SID" -version 1 >/dev/null
  IDX=$((IDX + 1))
done
# 一致性测试所需的多版本快照（RemotePsiSessionConsistencyTest：document 9000, v1/v2/v3）
mkdir -p "$SNAP_DIR/consistency"
"$ROOT/integration/gowriter" -src 'func add(a, b) { return a; }' -out "$SNAP_DIR/consistency" \
  -session 9 -document 9000 -tree 9001 -snapshot 9001 -version 1 >/dev/null
"$ROOT/integration/gowriter" -src 'func sum(m, n) { return m; }' -out "$SNAP_DIR/consistency" \
  -session 9 -document 9000 -tree 9001 -snapshot 9002 -version 2 >/dev/null
"$ROOT/integration/gowriter" -src 'func v3 text here(x) { return x; }' -out "$SNAP_DIR/consistency" \
  -session 9 -document 9000 -tree 9001 -snapshot 9003 -version 3 >/dev/null
# RuntimeSpiTest 依赖的乱序脚本快照（9102/9103，依赖必须显式声明保证可重复执行）
"$ROOT/integration/gowriter" -src 'func v2 snapshot(x) { return x; }' -out "$SNAP_DIR/consistency" \
  -session 9 -document 9100 -tree 9101 -snapshot 9102 -version 2 >/dev/null
"$ROOT/integration/gowriter" -src 'func v3 snapshot(x) { return x; }' -out "$SNAP_DIR/consistency" \
  -session 9 -document 9100 -tree 9101 -snapshot 9103 -version 3 >/dev/null

echo "===== [2/4] 编译适配层 + 测试（JDK25）====="
rm -rf "$OUT" && mkdir -p "$OUT/test"
if ! "$JDK/bin/javac" -cp "$CP" -d "$OUT" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/Json.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/ProjectedIndex.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TcpRpcChannel.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/semantic/TcpSemanticRpcClient.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/ControlChannel.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/lifecycle/SnapshotLifecycle.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotValidator.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/runtime/RemoteRuntime.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/runtime/RuntimeSupport.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/runtime/GoRemoteRuntime.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/runtime/MockRemoteRuntime.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/runtime/RemoteRuntimeLoader.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/runtime/SnapshotSource.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/shm/ShmArenaReader.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/shm/ShmSnapshotSource.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/shm/ShmCommandChannel.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/shm/ShmRemoteRuntime.java" \
  "$HERE"/src/main/java/dev/remotepsi/psi/*.java >"$OUT/compile-main.log" 2>&1; then
  cat "$OUT/compile-main.log"; echo "[error] 适配层编译失败"; exit 3
fi
if ! "$JDK/bin/javac" -cp "$CP:$OUT" -d "$OUT/test" \
  "$HERE"/src/test/java/dev/remotepsi/psi/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/*.java \
  "$HERE"/src/test/java/org/intellij/sdk/language/psi/*.java >"$OUT/compile-test.log" 2>&1; then
  cat "$OUT/compile-test.log"; echo "[error] 测试编译失败"; exit 3
fi
# Phase 12：生成 Go 移植版 dump 基线，供 SimpleParsingDumpTest 逐字节对照 IDEA 原生 PSI
(cd "$ROOT/runtime-go" && go build -o "$ART/simpledump" ./cmd/simpledump)
"$ART/simpledump" "$ART/go-dump.txt"
# Phase 13：生成 Go 移植版 TOML dump 基线（复杂语言），供 TomlParsingDumpTest 逐字节对照
(cd "$ROOT/runtime-go" && go build -o "$ART/tomldump" ./cmd/tomldump)
"$ART/tomldump" "$ART/toml-go-dump.txt"
echo "main classes: $(find "$OUT" -name '*.class' | wc -l), test classes: $(find "$OUT/test" -name '*.class' | wc -l)"

echo "===== [3/4] 打 JAR + 插件描述符 ====="
(cd "$OUT" && "$JDK/bin/jar" cf remotepsi-adapter.jar dev)
(cd "$OUT/test" && "$JDK/bin/jar" cf remotepsi-tests.jar dev org)
# 2026.2：把插件装入 bundled plugins 目录（idea.home.path/plugins），
# 自定义 idea.plugins.path 会屏蔽 bundled 插件扫描导致依赖链断裂
PLUGIN_BUNDLED="$SDK/plugins/remotepsi-runtime/lib"
rm -rf "${PLUGIN_BUNDLED%/lib}" && mkdir -p "$PLUGIN_BUNDLED"
cp -r "$HERE/src/main/resources/META-INF" "$OUT/"
(cd "$OUT" && "$JDK/bin/jar" cf "$PLUGIN_BUNDLED/remotepsi-runtime.jar" dev META-INF/plugin.xml)
# 同步到独立 plugins.path（测试反射读取插件描述符用）
rm -rf "${PLUGIN_ROOT%/lib}" && mkdir -p "$PLUGIN_ROOT"
cp "$PLUGIN_BUNDLED/remotepsi-runtime.jar" "$PLUGIN_ROOT/"

echo "===== [4/4] 启动真实 IntelliJ 2026.2 平台测试 ====="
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
  -Dremote.psi.snapshot="$SNAP_DIR/snapshot-5001.bin"
  -Dremote.psi.snapshot.dir="$SNAP_DIR/consistency"
  -Dremote.psi.phase8.snapshots="$PHASE8_SNAPS"
  -Dremote.psi.shm.arena="$SHM_ARENA"
  -Dremote.psi.shm.cmd.arena="$SHM_CMD_ARENA"
  -Dremote.psi.semanticserver="$ART/semanticserver"
  -Drpsi.idea.dump.out="$ART/idea-dump.txt"
  -Drpsi.go.dump.out="$ART/go-dump.txt"
  -Drpsi.toml.idea.dump.out="$ART/toml-idea-dump.txt"
)
# 用 @argfile 传递超长 classpath（jar 数 > 500 时命令行超限）
ARGFILE="$OUT/java-args.txt"
printf -- '-cp "%s"\n' "$RUN_CP:$OUT/remotepsi-adapter.jar:$OUT/test/remotepsi-tests.jar" > "$ARGFILE"
"$JDK/bin/java" "@$ARGFILE" "${JAVA_OPTS[@]}" \
  org.junit.runner.JUnitCore \
  dev.remotepsi.psi.RemotePsiPlatformTest \
  dev.remotepsi.psi.DocumentWriteTest \
  dev.remotepsi.psi.VfsPluginTest \
  dev.remotepsi.psi.Phase8ConcurrencyTest \
  dev.remotepsi.psi.PsiFeaturesTest \
  dev.remotepsi.psi.RemotePsiSessionConsistencyTest \
  dev.remotepsi.psi.RuntimeSpiTest \
  dev.remotepsi.psi.AstNodeContractTest \
  dev.remotepsi.psi.RemoteAstNodeTest \
  dev.remotepsi.psi.RemoteWriteOpTest \
  dev.remotepsi.psi.ProjectedIndexPlatformTest \
  dev.remotepsi.psi.RealSemanticFeaturesTest \
  dev.remotepsi.psi.ShmTransportTest \
  dev.remotepsi.reader.SnapshotValidatorTest \
  org.intellij.sdk.language.SimpleParsingDumpTest \
  org.intellij.sdk.language.TomlParsingDumpTest

echo "===== [5/5] 移植正确性对照：Go dump vs IDEA 原生 PSI dump ====="
if diff -u "$ART/go-dump.txt" "$ART/idea-dump.txt" > "$ART/parity.diff" 2>&1; then
  echo "[PARITY] OK — Simple Language Go 移植版与 IDEA 原生 PSI dump 逐字节一致"
else
  echo "[PARITY] FAIL — 差异如下："; cat "$ART/parity.diff"
  echo "[error] Go 移植版与 IDEA 原生 PSI 不一致"; exit 4
fi
# Phase 13：复杂语言 TOML 的逐字节对照
if diff -u "$ART/toml-go-dump.txt" "$ART/toml-idea-dump.txt" > "$ART/toml-parity.diff" 2>&1; then
  echo "[PARITY-TOML] OK — TOML Go 移植版与 IDEA 原生 PSI dump 逐字节一致"
else
  echo "[PARITY-TOML] FAIL — 差异如下："; cat "$ART/toml-parity.diff"
  echo "[error] TOML Go 移植版与 IDEA 原生 PSI 不一致"; exit 4
fi
echo "===== 完成 ====="
