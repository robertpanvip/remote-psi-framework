#!/usr/bin/env bash
# 主代码统一编译（2026.2 SDK + Kotlin/Java 混编）。
# 迁移期：src/main/kotlin 下的 .kt 用 kotlinc 编；尚未迁移的 src/main/java/*.java 用 javac 编。
# 依赖 runtime-kotlin 的 .java 生产类一并编入。全部输出到 OUT/main。
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
SDK="$ART/idea-sdk-262"
JDK="$ART/jdk25"
KC="$ART/idea-2026.2-full/plugins/Kotlin/kotlinc/bin/kotlinc"
KSTD="$ART/idea-2026.2-full/plugins/Kotlin/kotlinc/lib/kotlin-stdlib.jar"
OUT="${OUT_MAIN:-$ART/probe-262/main}"

TF_JAR="$ART/test-framework-262.8665.258.jar"
TF_CORE="$ART/test-framework-core-262.8665.258.jar"
TF_COMMON="$ART/test-framework-common-262.8665.258.jar"
JUNIT="$ART/junit-4.13.2.jar"
EXTRA=$(ls "$ART"/hamcrest-*.jar "$ART"/opentest4j-*.jar "$ART"/apiguardian-*.jar "$ART"/jetCheck-*.jar "$ART"/assertj-*.jar 2>/dev/null | tr '\n' ':')
CP=$(ls "$SDK/lib"/*.jar | tr '\n' ':')${TF_JAR}:${TF_CORE}:${TF_COMMON}:${JUNIT}:${EXTRA}

rm -rf "$OUT" && mkdir -p "$OUT"

# 1) runtime-kotlin 生产类（Java）
find "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi" -name "*.java" \
  ! -name "*Test.java" ! -name "Main.java" ! -name "*Bench.java" > /tmp/rpsi-main-srcs.txt

# 2) Kotlin 主代码（byId 链 + 已迁移的 Remote*）
find "$HERE/src/main/kotlin" -name "*.kt" > /tmp/rpsi-main-kt.txt

# 3) 剩余 Java 主代码（未迁移的 Remote*）
find "$HERE/src/main/java/dev/remotepsi/psi" -name "*.java" > /tmp/rpsi-main-java.txt
JCOUNT=$(wc -l < /tmp/rpsi-main-java.txt)

echo "===== kotlinc: $(wc -l < /tmp/rpsi-main-kt.txt) Kotlin + $JCOUNT Java (symbol resolution) ====="
# Kotlin 与 Java 双向依赖：Kotlin 引用未迁移的 Java 类，Java 引用已迁移的 Kotlin 类。
# 必须把 Java 源一起交给 kotlinc 做符号解析（kotlinc 只输出 Kotlin 的 class）。
if [ -s /tmp/rpsi-main-kt.txt ]; then
  cat /tmp/rpsi-main-kt.txt /tmp/rpsi-main-java.txt /tmp/rpsi-main-srcs.txt > /tmp/rpsi-kotlinc-all.txt
  JAVA_HOME="$JDK" "$KC" -jvm-target 21 -cp "$CP" -d "$OUT" @/tmp/rpsi-kotlinc-all.txt 2>&1 | head -60
  [ "${PIPESTATUS[0]}" -eq 0 ] || exit 1
fi

if [ "$JCOUNT" -gt 0 ]; then
  echo "===== javac: $JCOUNT Java files (remaining) ====="
  cat /tmp/rpsi-main-srcs.txt /tmp/rpsi-main-java.txt > /tmp/rpsi-main-alljava.txt
  # --release 21：产物须在 Java 21 IDE（idea-plugin jvmToolchain=21）上可加载；
  # 不用 --release 时 JDK25 javac 默认产 v69 字节码，Java 21 运行时抛 UnsupportedClassVersionError。
  "$JDK/bin/javac" --release 21 -cp "$CP:$OUT" -d "$OUT" @/tmp/rpsi-main-alljava.txt 2>&1 | head -40
  [ "${PIPESTATUS[0]}" -eq 0 ] || exit 1
fi

echo "===== OK: $(find "$OUT" -name '*.class' | wc -l) classes in $OUT ====="
