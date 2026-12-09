#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Remote PSI Runtime - 真实跨进程集成测试（Phase 1 + Phase 2）
# 关键点：Go 与 Java 是两个独立进程，通过文件 Snapshot 交换数据，不共享地址空间。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/integration"
SNAP_DIR="$HERE/snapshots"
SRC='func 加法(甲, 乙) { return 甲; }'   # 含中文，验证 UTF-8/UTF-16

echo "============================================================"
echo " 跨进程集成测试 (Go writer <-> Java reader) - Phase 1 + Phase 2"
echo "============================================================"

# 清理旧快照
rm -rf "$SNAP_DIR"; mkdir -p "$SNAP_DIR" "$HERE/classes"

# 编译：产物不存在或源码新于 class 时重编（避免协议升级后陈旧 class 误读）
JAVA_SRCS=(
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java"
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotValidator.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/Main.java"
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/QueryTest.java"
)
need_java_build=0
if [ ! -f "$HERE/classes/dev/remotepsi/reader/QueryTest.class" ]; then
  need_java_build=1
else
  for s in "${JAVA_SRCS[@]}"; do
    if [ "$s" -nt "$HERE/classes/dev/remotepsi/reader/QueryTest.class" ]; then need_java_build=1; break; fi
  done
fi
if [ ! -x "$HERE/gowriter" ] || [ "$need_java_build" -eq 1 ]; then
  echo "[build] 编译 Go writer 与 Java reader/QueryTest ..."
  (cd "$ROOT/runtime-go" && go build -o "$HERE/gowriter" ./cmd/gowriter)
  rm -rf "$HERE/classes/dev/remotepsi/reader"
  javac -d "$HERE/classes" "${JAVA_SRCS[@]}"
fi

run_case() {
  local snap_id="$1" ver="$2" src="$3"
  echo ""
  echo "--- Case: snapshotId=$snap_id version=$ver ---"
  # 独立进程 1：Go 写
  "$HERE/gowriter" -src "$src" -out "$SNAP_DIR" -session 1 -document 100 \
    -tree 1001 -snapshot "$snap_id" -version "$ver" > "$HERE/expected.json"
  # 独立进程 2：Java 只读映射
  java -cp "$HERE/classes" dev.remotepsi.reader.Main \
    "$SNAP_DIR/snapshot-$snap_id.bin" > "$HERE/actual.json"
  # 比对
  python3 "$HERE/verify_cross_process.py"
}

# Case 1: 基础双端一致性
run_case 5001 7 "$SRC"

# Case 2: 发布新快照后，旧快照仍可被独立 reader 读取（不可变 + 多版本共存）
echo ""
echo "--- Case: 发布 v2 后，v1 仍可读 ---"
"$HERE/gowriter" -src 'func 加法(甲, 乙) { return 甲 + 乙; }' -out "$SNAP_DIR" \
  -session 1 -document 100 -tree 1001 -snapshot 5002 -version 8 > "$HERE/expected.json"
java -cp "$HERE/classes" dev.remotepsi.reader.Main "$SNAP_DIR/snapshot-5001.bin" > "$HERE/actual.json"
python3 -c "
import json
a=json.load(open('$HERE/actual.json'))
assert a['snapshotId']==5001, a['snapshotId']
assert a['version']==7, a['version']
print('PASS - v2 已发布，v1 (snapshotId=5001) 仍以原版本可读')
"
java -cp "$HERE/classes" dev.remotepsi.reader.Main "$SNAP_DIR/snapshot-5002.bin" > "$HERE/actual.json"
python3 -c "
import json
a=json.load(open('$HERE/actual.json'))
assert a['snapshotId']==5002 and a['version']==8
print('PASS - v2 (snapshotId=5002) 可读')
"

# Case 3: Go 进程崩溃后，已发布快照仍可读（Go 已退出，Java 独立读取）
echo ""
echo "--- Case: Go 进程已退出，已发布 Snapshot 仍可读 ---"
java -cp "$HERE/classes" dev.remotepsi.reader.Main "$SNAP_DIR/snapshot-5001.bin" > "$HERE/actual.json"
python3 -c "
import json
a=json.load(open('$HERE/actual.json'))
print('PASS - Go 进程不存在时，Java 仍成功读取已发布快照:', a['sourceText'])
"

# Case 4: 损坏快照必须被拒绝（边界校验）
echo ""
echo "--- Case: 损坏 Snapshot 被拒绝 ---"
cp "$SNAP_DIR/snapshot-5001.bin" "$SNAP_DIR/corrupt.bin"
python3 -c "
p='$SNAP_DIR/corrupt.bin'
d=bytearray(open(p,'rb').read())
d[0]=0x00  # 破坏 magic
open(p,'wb').write(d)
"
if java -cp "$HERE/classes" dev.remotepsi.reader.Main "$SNAP_DIR/corrupt.bin" > /dev/null 2>&1; then
  echo "FAIL - 损坏快照未被拒绝"; exit 1
else
  echo "PASS - magic 损坏的 Snapshot 被 reader 拒绝"
fi
rm -f "$SNAP_DIR/corrupt.bin"

# Case 5: Phase 2 - nodeId O(1) 反查 + findElementAt 二分定位
echo ""
echo "--- Case: Phase 2 查询验证 (nodeId index + findElementAt) ---"
"$HERE/gowriter" -src "$SRC" -out "$SNAP_DIR" -session 1 -document 100 \
  -tree 1001 -snapshot 5001 -version 7 > "$HERE/expected.json"
U16LEN=$(python3 -c "import json;print(json.load(open('$HERE/expected.json'))['sourceUtf16Length'])")
java -cp "$HERE/classes" dev.remotepsi.reader.QueryTest \
  "$SNAP_DIR/snapshot-5001.bin" "$U16LEN" > "$HERE/query.json"
python3 "$HERE/verify_phase2.py"

echo ""
echo "============================================================"
echo " 全部跨进程集成测试通过 (Phase 1 + Phase 2)"
echo "============================================================"
