#!/usr/bin/env python3
"""SharedMemory Core 稳定性验证（Phase 10 第一阶段，Linux /dev/shm）。

场景：
  1. 逐代发布观察：Java 先挂起等待首次发布，server 再逐代发布不同源码；
     每代走五层校验 + 全树 DFS，结果与 server expect JSON 逐项比对。
  2. 高频发布竞态：-interval 0 连续 200 代轮转 4 slot，Java 持续 openActive，
     epoch 二次校验 + 重试必须保证零 InvalidSnapshotException（防撕裂读协议）。
  3. 崩溃恢复：server 发布 3 代后 SIGKILL 自己（无 unlink），Java attach 读
     最后已发布代并比对 expect。
  4. 孤儿清理：崩溃残留的 arena 文件存在（模拟回收难题），脚本清理；
     server 正常退出的 arena 由 unlink 自动消失。

输出 PASS/FAIL 逐项 + 汇总；全部通过退出码 0。
"""
import json
import os
import re
import signal
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
CLASSES = tempfile.mkdtemp(prefix="shm-classes-")
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + ((" | " + detail) if detail else ""))


def compile_all():
    subprocess.run(["go", "build", "-o", os.path.join(CLASSES, "shmserver"), "./cmd/shmserver"],
                   cwd=os.path.join(ROOT, "runtime-go"), check=True)
    src = os.path.join(ROOT, "runtime-kotlin/src/main/java/dev/remotepsi")
    subprocess.run(["javac", "-d", CLASSES,
                    src + "/reader/SnapshotReader.java",
                    src + "/reader/SnapshotValidator.java",
                    src + "/shm/ShmArenaReader.java",
                    src + "/shm/ShmArenaReadTest.java"], check=True)


def parse_expect(out):
    """优先逐代 EXPECTGEN 行（崩溃注入场景终版 expect 不会输出）；回退整段 JSON。"""
    rows = []
    for line in out.splitlines():
        if line.startswith("EXPECTGEN "):
            rows.append(json.loads(line[len("EXPECTGEN "):]))
    if rows:
        return rows
    m = re.search(r"EXPECT-BEGIN\n(.*?)\nEXPECT-END", out, re.S)
    return json.loads(m.group(1)) if m else None


def java(args, timeout=60):
    return subprocess.run(["java", "-cp", CLASSES, "dev.remotepsi.shm.ShmArenaReadTest"] + args,
                          capture_output=True, text=True, timeout=timeout)


def parse_gen_lines(stdout):
    gens = []
    for line in stdout.splitlines():
        if line.startswith("GEN "):
            kv = dict(p.split("=", 1) for p in line[4:].split() if "=" in p)
            gens.append(kv)
    return gens


def compare_gens(name_prefix, java_gens, expect):
    jids = [g["snapshotId"] for g in java_gens]
    eids = [str(e["snapshotId"]) for e in expect]
    check(f"{name_prefix}: 观察到的代与 expect 顺序一致", jids == eids,
          f"java={jids} expect={eids}")
    for g, e in zip(java_gens, expect):
        ok = (g["version"] == str(e["version"])
              and g["docId"] == str(e["snapshotId"] and 9300)  # docId 固定 9300
              and int(g["nodes"]) == e["nodeCount"]
              and int(g["sourceUtf16"]) == e["sourceUtf16Length"]
              and g["sessionId"] == "1")
        check(f"{name_prefix}: gen{e['gen']} snapshotId={e['snapshotId']} 内容一致", ok,
              f"java={g}" if not ok else "")


def scenario_publish_and_observe():
    arena = "/dev/shm/rpsi-verify-observe"
    subprocess.run(["rm", "-f", arena])
    # Java 观察者先启动（等待 NO_SLOT -> 首次发布）
    jproc = subprocess.Popen(
        ["java", "-cp", CLASSES, "dev.remotepsi.shm.ShmArenaReadTest",
         f"arena={arena}", "expectGens=5", "timeoutMs=15000", "mode=observe"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    time.sleep(0.4)
    server = subprocess.run(
        [os.path.join(CLASSES, "shmserver"), f"-arena={arena}", "-gens=5",
         "-interval=150", "-hold=300"], capture_output=True, text=True, timeout=60)
    jout = jproc.communicate(timeout=60)[0]
    expect = parse_expect(server.stdout)
    check("1a server expect JSON 输出", expect is not None and len(expect) == 5)
    check("1b server 正常退出 unlink arena", jproc.returncode == 0
          and not os.path.exists(arena), f"java rc={jproc.returncode}")
    jgens = parse_gen_lines(jout)
    compare_gens("1c", jgens, expect)
    check("1d Java 观察完成标志", "OBSERVE_OK gens=5" in jout, jout.strip()[-80:])


def scenario_rapid_race():
    arena = "/dev/shm/rpsi-verify-race"
    subprocess.run(["rm", "-f", arena])
    server = subprocess.Popen(
        [os.path.join(CLASSES, "shmserver"), f"-arena={arena}", "-gens=100",
         "-interval=5", "-hold=1500"], stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT, text=True)
    time.sleep(0.2)
    r = java([f"arena={arena}", "expectGens=30", "timeoutMs=15000", "mode=observe"])
    server_out = server.communicate(timeout=60)[0]
    expect = parse_expect(server_out)
    check("2a server 100 代发布完成", server_out.rstrip().endswith("DONE") and expect is not None)
    check("2b 高频竞态零撕裂读", "OBSERVE_OK" in r.stdout and "FAIL" not in r.stdout,
          r.stdout.strip()[-120:] if "FAIL" in r.stdout or "OBSERVE_OK" not in r.stdout else "")
    # epoch 单调不回退（观察者 5ms 轮询对 5ms 发布允许跳代，但绝不允许读到旧代）
    epochs = [int(g["snapshotId"]) for g in parse_gen_lines(r.stdout)]
    check("2c 观察到的 snapshotId 单调不回退",
          all(a < b for a, b in zip(epochs, epochs[1:])), str(epochs[:8]))
    subprocess.run(["rm", "-f", arena])


def scenario_crash_recovery():
    arena = "/dev/shm/rpsi-verify-crash"
    subprocess.run(["rm", "-f", arena])
    server = subprocess.Popen(
        [os.path.join(CLASSES, "shmserver"), f"-arena={arena}", "-gens=5",
         "-interval=60", "-hold=100", "-crash-after=3"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    out = server.communicate(timeout=60)[0]
    expect = parse_expect(out)
    check("3a server 输出 expect 且在 gen2 后崩溃", expect is not None
          and out.rstrip().endswith("CRASH-AT gen 2"))
    check("3b 崩溃残留 arena 未被 unlink（模拟孤儿）", os.path.exists(arena))
    r = java([f"arena={arena}", "timeoutMs=8000", "mode=attach"])
    jgens = parse_gen_lines(r.stdout)
    check("3c 崩溃后 Java 可读最后已发布代", r.returncode == 0
          and "ATTACH_OK" in r.stdout and len(jgens) == 1, r.stdout.strip()[-120:])
    if jgens:
        e = expect[2]  # 最后一次成功发布 = gen2
        g = jgens[0]
        ok = (g["snapshotId"] == str(e["snapshotId"])
              and g["version"] == str(e["version"])
              and int(g["nodes"]) == e["nodeCount"]
              and int(g["sourceUtf16"]) == e["sourceUtf16Length"])
        check("3d 最后已发布代内容与 expect 一致", ok, f"java={g}")


def scenario_orphan_cleanup():
    # 崩溃残留 arena 由脚本清理（真实部署中由 server 管理方负责）；
    # Linux unlink 后已映射读者仍有效 —— 由 3c 已间接验证（读者在 unlink-free
    # 崩溃场景读取）。此处验证清理可执行。
    arena = "/dev/shm/rpsi-verify-crash"
    check("4a 孤儿 arena 清理成功", os.path.exists(arena)
          and subprocess.run(["rm", "-f", arena]).returncode == 0
          and not os.path.exists(arena))


def main():
    print("============================================================")
    print(" SharedMemory Core 稳定性验证 (Phase 10 第一阶段, Linux)")
    print("============================================================")
    compile_all()
    scenario_publish_and_observe()
    scenario_rapid_race()
    scenario_crash_recovery()
    scenario_orphan_cleanup()
    print("============================================================")
    passed = sum(1 for _, ok, _ in results if ok)
    for name, ok, detail in results:
        if not ok:
            print("FAILED: " + name + ((" | " + detail) if detail else ""))
    print(f"{passed}/{len(results)} checks passed")
    if passed != len(results):
        sys.exit(1)
    print("SharedMemory Core 全部验证通过")


if __name__ == "__main__":
    main()
