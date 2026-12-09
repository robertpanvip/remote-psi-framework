#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# Remote PSI Runtime - Phase 8 分片映射验证（Go writer <-> Java segmented reader）
# 目标：用小 segmentSize 强制单文件被映射为多个只读窗口，验证跨窗口读取 Header、
# NodeRecord、StringTable、SourceText 与 Phase 2 查询索引仍然一致。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/integration"
SNAP_DIR="$HERE/snapshots-phase8"
SRC_DIR="$HERE/phase8-src"

echo "============================================================"
echo " Phase 8 分片映射验证 (Go writer <-> Java segmented reader)"
echo "============================================================"

rm -rf "$SNAP_DIR" "$SRC_DIR"; mkdir -p "$SNAP_DIR" "$SRC_DIR" "$HERE/classes"

echo "[build] 编译 Go writer 与 Java reader..."
(cd "$ROOT/runtime-go" && go build -o "$HERE/gowriter" ./cmd/gowriter)
javac -d "$HERE/classes" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotReader.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/SnapshotValidator.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/Main.java" \
  "$ROOT/runtime-kotlin/src/main/java/dev/remotepsi/reader/QueryTest.java"

python3 - "$HERE" <<'PY'
import sys
from pathlib import Path
here = Path(sys.argv[1])
small = here / "phase8-src" / "small.rpsi"
medium = here / "phase8-src" / "medium.rpsi"
small.write_text("func 加法(甲, 乙) { return 甲; }", encoding="utf-8")
medium.write_text(" ".join(f"func f{i}(甲) {{ return 甲; }}" for i in range(80)), encoding="utf-8")
print(f"[fixture] small={small.stat().st_size}B medium={medium.stat().st_size}B")
PY

run_case() {
  local sid="$1" seg="$2" srcfile="$3" label="$4"
  echo ""
  echo "--- Case: $label (snapshotId=$sid, segmentSize=$seg) ---"

  "$HERE/gowriter" -srcfile "$srcfile" -out "$SNAP_DIR" -session 1 -document 100 \
    -tree 1001 -snapshot "$sid" -version 90 > "$HERE/expected.json"

  local java_opts=()
  if [ "$seg" != "default" ]; then
    java_opts+=("-Drpsi.mmap.segmentSize=$seg")
  fi

  java "${java_opts[@]}" -cp "$HERE/classes" dev.remotepsi.reader.Main \
    "$SNAP_DIR/snapshot-$sid.bin" > "$HERE/actual.json"
  python3 "$HERE/verify_cross_process.py"

  python3 - "$seg" "$HERE/actual.json" <<'PY'
import json, sys
seg_arg, path = sys.argv[1], sys.argv[2]
a = json.load(open(path))
if seg_arg == "default":
    assert a["segmentSize"] == 1073741824, a["segmentSize"]
    assert a["segmentCount"] == 1, a["segmentCount"]
else:
    assert a["segmentSize"] == int(seg_arg), a["segmentSize"]
    assert a["segmentCount"] > 1, a["segmentCount"]
print(f"PASS - segmented mmap: size={a['segmentSize']} windows={a['segmentCount']}")
PY

  local u16len
  u16len=$(python3 -c "import json;print(json.load(open('$HERE/expected.json'))['sourceUtf16Length'])")
  java "${java_opts[@]}" -cp "$HERE/classes" dev.remotepsi.reader.QueryTest \
    "$SNAP_DIR/snapshot-$sid.bin" "$u16len" > "$HERE/query.json"
  python3 "$HERE/verify_phase2.py"
}

# Case 1: segmentSize=40，Header(136B) 与每个 64B NodeRecord 都必然跨窗口。
run_case 6001 40 "$SRC_DIR/small.rpsi" "小文件强制跨段"

# Case 2: 中等节点表 + 512B 窗口，验证多节点表跨窗口与 O(1) 索引。
run_case 6002 512 "$SRC_DIR/medium.rpsi" "中等节点表跨段"

# Case 3: 默认单窗口路径不回归。
run_case 6003 default "$SRC_DIR/small.rpsi" "默认单窗口回归"

echo ""
echo "============================================================"
echo " Phase 8 分片映射验证通过（注意：用强制小窗口验证跨段逻辑，"
echo " 未在本环境真实生成 >2GB 文件）"
echo "============================================================"
