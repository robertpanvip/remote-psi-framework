#!/usr/bin/env python3
"""
跨进程集成测试比对器：
  - Go writer 进程写 Snapshot 并输出期望值 JSON
  - Java reader 进程独立只读映射并输出实际值 JSON
  - 本脚本验证双端数据完全一致（nodeId 按 uint64 位模式比对）

退出码 0 表示全部通过，非 0 表示失败。
"""
import json
import sys
from pathlib import Path

HERE = Path(__file__).parent
exp = json.loads((HERE / "expected.json").read_text())
act = json.loads((HERE / "actual.json").read_text())

U64_MASK = 0xFFFFFFFFFFFFFFFF
errors = []

def check(cond, msg):
    if not cond:
        errors.append(msg)

# 1. Header 身份字段
for k in ["sessionId", "documentId", "treeId", "snapshotId", "version",
          "languageId", "parserVersion"]:
    check(exp.get(k) == act.get(k), f"header {k}: go={exp.get(k)} java={act.get(k)}")

# 2. 节点数量
check(len(exp["nodes"]) == act["nodeCount"], f"node count: go={len(exp['nodes'])} java={act['nodeCount']}")

# 3. 按 uint64 位模式建立 ID 集合
exp_ids = {n["nodeId"] for n in exp["nodes"]}
act_ids = {n["nodeId"] & U64_MASK for n in act["nodes"]}
check(exp_ids == act_ids, f"nodeId set mismatch: only-go={exp_ids-act_ids} only-java={act_ids-exp_ids}")

# 4. 逐节点比对（用 nodeId 做 join）
emap = {n["nodeId"]: n for n in exp["nodes"]}
amap = {n["nodeId"] & U64_MASK: n for n in act["nodes"]}
for nid in exp_ids & act_ids:
    e, a = emap[nid], amap[nid]
    for k in ["typeId", "name", "startByte", "endByte"]:
        check(e[k] == a[k], f"node {nid} {k}: go={e[k]!r} java={a[k]!r}")

# 5. UTF-16 偏移由 Java 端独立从源文本重算并自校验
check(all(n["utf16Verified"] for n in act["nodes"]), "some nodes failed UTF-16 offset verification")

# 6. 源码文本 UTF-8 往返
check(exp["sourceLenBytes"] == act["sourceUtf8Bytes"], f"sourceLen: go={exp['sourceLenBytes']} java={act['sourceUtf8Bytes']}")

if errors:
    print("FAIL - cross-process verification failed:")
    for e in errors:
        print("  -", e)
    sys.exit(1)

print("PASS - cross-process verification succeeded")
print(f"  nodes compared: {len(exp_ids)}")
print(f"  snapshotId: {exp['snapshotId']}")
print(f"  fields verified: sessionId/documentId/treeId/snapshotId/version/languageId/parserVersion, "
      f"nodeId/typeId/name/startByte/endByte, UTF-16 offsets, UTF-8 source length")
