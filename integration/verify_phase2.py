#!/usr/bin/env python3
"""
Phase 2 查询验证比对器：
  - expected.json : Go writer 权威输出（含每个节点的 flags/utf16 区间）
  - query.json    : Java QueryTest 进程输出（getNode 反查 + findElementAt 结果）
  - 独立计算每个 offset 的期望叶子（与 Java 二分实现交叉验证）
"""
import json
import sys
from pathlib import Path

HERE = Path(__file__).parent
exp = json.loads((HERE / "expected.json").read_text())
qry = json.loads((HERE / "query.json").read_text())

errors = []
def check(cond, msg):
    if not cond:
        errors.append(msg)

# ---------- 1. nodeId -> index 反查 ----------
# Go 期望的 (nodeId -> index) 映射（按节点在文件中的顺序）
go_nodes = exp["nodes"]
check(len(go_nodes) == len(qry["nodeLookups"]), "nodeLookups count mismatch")

for i, gnode in enumerate(go_nodes):
    lookup = qry["nodeLookups"][i]
    nid = gnode["nodeId"]
    check(lookup["nodeId"] == nid, f"lookup[{i}] nodeId: go={nid} java={lookup['nodeId']}")
    check(lookup["index"] == i, f"lookup[{i}] index mismatch")
    check(lookup["foundIndex"] == i, f"getNode({nid}) returned index {lookup['foundIndex']}, want {i}")
    check(lookup["name"] == gnode["name"], f"lookup[{i}] name mismatch")

# ---------- 2. findElementAt 独立期望计算 ----------
# 用 Go 权威 flags + utf16 区间，独立计算每个 offset 应命中的最深叶子。
FLAG_LEAF = 1
leaves = [
    (n["startUtf16"], n["endUtf16"], n["nodeId"], n["name"])
    for n in go_nodes if n["flags"] & FLAG_LEAF
]
# 按 start 排序
leaves.sort(key=lambda x: x[0])

def expected_at(off):
    pos = -1
    for i, (s, e, _, _) in enumerate(leaves):
        if s <= off:
            pos = i
        else:
            break
    if pos < 0:
        return None
    s, e, nid, name = leaves[pos]
    return (nid, name) if off < e else None

probes = qry["elementProbes"]
utf16_len = exp["sourceUtf16Length"]
check(len(probes) == utf16_len + 1, f"probes count: got {len(probes)} want {utf16_len+1}")

for p in probes:
    off = p["offset"]
    want = expected_at(off)
    got_id = p["nodeId"]
    got_name = p["name"]
    if want is None:
        check(got_id is None, f"findElementAt({off}): expected None, got id={got_id} name={got_name}")
    else:
        want_id, want_name = want
        check(got_id == want_id, f"findElementAt({off}): expected id={want_id}, got {got_id}")
        check(got_name == want_name, f"findElementAt({off}): expected name={want_name!r}, got {got_name!r}")

# ---------- 汇总 ----------
if errors:
    print("FAIL - Phase 2 verification failed:")
    for e in errors:
        print("  -", e)
    sys.exit(1)

print("PASS - Phase 2 verification succeeded")
print(f"  nodeId lookups verified: {len(go_nodes)} (O(1) index, unsigned-safe)")
print(f"  findElementAt probes verified: {len(probes)} offsets (binary search)")
print(f"  leaf nodes: {len(leaves)}")
