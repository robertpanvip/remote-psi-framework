#!/usr/bin/env python3
"""SPSC 命令环稳定性验证（Phase 10 第二阶段②，Linux /dev/shm）。

场景：
  1. PING 往返：Java→Go→Java 命令环闭环（零 TCP、零 RPC）。
  2. CHANGE_DOCUMENT 换代：Java 发 UTF-16 编辑，Go 应用编辑→重解析→发布新代，
     响应带 version/snapshotId/activeSlot；再 QUERY 确认权威文本已更新。
  3. 版本单调：重复 CHANGE 用旧 version 必须被拒绝（ok=false）。
  4. 超时（R33 修复）：SIGSTOP server 后 Java call 必须在 timeoutMs 内抛超时，
     绝不永久阻塞；SIGCONT 后可继续服务。
  5. 未注册 op：明确拒绝（ok=false），不伪装成功。
  6. 崩溃后通道不可用：SIGKILL server 后残留 arena 上 call 超时（无消费者），
     脚本清理孤儿 arena；SHUTDOWN 正常退出自动 unlink。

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
CLASSES = tempfile.mkdtemp(prefix="shmcmd-classes-")
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + ((" | " + detail) if detail else ""))


def compile_all():
    subprocess.run(["go", "build", "-o", os.path.join(CLASSES, "shmserver"), "./cmd/shmserver"],
                   cwd=os.path.join(ROOT, "runtime-go"), check=True)
    src = os.path.join(ROOT, "runtime-kotlin/src/main/java/dev/remotepsi")
    subprocess.run(["javac", "-d", CLASSES,
                    src + "/lifecycle/Json.java",
                    src + "/reader/SnapshotReader.java",
                    src + "/reader/SnapshotValidator.java",
                    src + "/shm/ShmArenaReader.java",
                    src + "/shm/ShmCommandChannel.java",
                    src + "/shm/ShmSnapshotSource.java",
                    src + "/shm/ShmCommandTest.java",
                    src + "/runtime/SnapshotSource.java",
                    src + "/runtime/RuntimeSupport.java",
                    src + "/runtime/RemoteRuntime.java",
                    src + "/shm/ShmRemoteRuntime.java"], check=True)


def java(scenario, arena, timeout_ms=3000, op=None, timeout=30):
    args = ["java", "-cp", CLASSES, "dev.remotepsi.shm.ShmCommandTest",
            "arena=" + arena, "scenario=" + scenario, "timeoutMs=" + str(timeout_ms)]
    if op:
        args.append("op=" + op)
    return subprocess.run(args, capture_output=True, text=True, timeout=timeout)


def start_server(arena):
    return subprocess.Popen(
        [os.path.join(CLASSES, "shmserver"), "-arena=" + arena, "-commands",
         "-slots=8", "-cmd-ring=65536", "-snapshot-base=9800", "-document=9300"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


def wait_ready(proc, timeout=10):
    deadline = time.time() + timeout
    buf = ""
    while time.time() < deadline:
        line = proc.stdout.readline()
        if line:
            buf += line
            if "COMMAND-READY" in line:
                return True, buf
        time.sleep(0.02)
    return False, buf


def main():
    compile_all()
    check("0 编译 Go shmserver + Java 命令通道", True)
    arena = "/dev/shm/rpsi-cmd-verify-%d" % os.getpid()
    if os.path.exists(arena):
        os.remove(arena)

    # --- 1. PING 往返 + 2. CHANGE 换代 ---
    proc = start_server(arena)
    try:
        ready, log = wait_ready(proc)
        check("1a server 命令环就绪", ready, log.strip().splitlines()[-1] if log.strip() else "")

        r = java("ping", arena)
        check("1b PING 往返", "SCENARIO_OK" in r.stdout and "PASS ping.pong" in r.stdout,
              r.stdout.strip().replace("\n", ";"))

        r = java("change", arena)
        out = r.stdout
        check("2a CHANGE_DOCUMENT 换代+权威文本更新", "SCENARIO_OK" in out,
              out.strip().replace("\n", ";"))
        m = re.search(r"RESULT snapshotId=(\d+)", out)
        check("2b 新 snapshotId 递增", bool(m) and int(m.group(1)) > 9800,
              m.group(1) if m else "no snapshotId")
        m2 = re.search(r"RESULT activeSlot=(\d+)", out)
        check("2c 发布 slot 有效", bool(m2) and 0 <= int(m2.group(1)) < 8,
              m2.group(1) if m2 else "no activeSlot")

        # --- 3. 版本单调：用旧 version=1 再发 CHANGE 必须被拒 ---
        r = java("call-once", arena, op='{"op":"CHANGE_DOCUMENT","documentId":9300,"version":1,"edits":[]}')
        check("3 旧版本 CHANGE 被拒绝", "RESULT ok=false" in r.stdout and "SCENARIO_OK" in r.stdout,
              r.stdout.strip().replace("\n", ";"))

        # --- 5. 未注册 op 明确拒绝 ---
        r = java("call-once", arena, op='{"op":"NO_SUCH_OP"}')
        check("5 未注册 op 明确拒绝", "RESULT ok=false" in r.stdout,
              r.stdout.strip().replace("\n", ";"))

        # --- 4. 超时（R33）：SIGSTOP server 后 call 必须超时 ---
        proc.send_signal(signal.SIGSTOP)
        try:
            r = java("call-once", arena, timeout_ms=800, op='{"op":"PING"}', timeout=15)
            check("4 SIGSTOP 后 call 在 800ms 超时（不永久阻塞）",
                  "SCENARIO_TIMEOUT" in r.stdout and "TIMEOUT" in r.stdout,
                  r.stdout.strip().replace("\n", ";"))
        finally:
            proc.send_signal(signal.SIGCONT)
        time.sleep(0.2)
        r = java("ping", arena, timeout_ms=3000)
        check("4b SIGCONT 后通道恢复", "SCENARIO_OK" in r.stdout,
              r.stdout.strip().replace("\n", ";"))

        # --- 6a. SHUTDOWN 正常退出自动 unlink ---
        r = java("call-once", arena, op='{"op":"SHUTDOWN"}')
        check("6a SHUTDOWN 被接受", "RESULT ok=true" in r.stdout,
              r.stdout.strip().replace("\n", ";"))
        proc.wait(timeout=10)
        time.sleep(0.2)
        check("6b 正常退出 arena 自动 unlink", not os.path.exists(arena),
              "arena exists" if os.path.exists(arena) else "gone")
    finally:
        if proc.poll() is None:
            proc.kill()
        proc.wait(timeout=10)
        if os.path.exists(arena):
            os.remove(arena)

    # --- 6c. 崩溃后通道不可用：无消费者 → 超时 ---
    arena2 = "/dev/shm/rpsi-cmd-crash-%d" % os.getpid()
    if os.path.exists(arena2):
        os.remove(arena2)
    proc2 = start_server(arena2)
    try:
        ready, _ = wait_ready(proc2)
        check("6c 崩溃场景 server 就绪", ready)
        proc2.kill()  # SIGKILL：无 unlink、无 SHUTDOWN
        proc2.wait(timeout=10)
        r = java("call-once", arena2, timeout_ms=700, op='{"op":"PING"}', timeout=15)
        check("6d server 崩溃后 call 超时（无消费者）",
              "SCENARIO_TIMEOUT" in r.stdout, r.stdout.strip().replace("\n", ";"))
        check("6e 崩溃残留 arena 存在（契约：管理方清理）", os.path.exists(arena2))
    finally:
        if proc2.poll() is None:
            proc2.kill()
        proc2.wait(timeout=10)
        if os.path.exists(arena2):
            os.remove(arena2)

    passed = sum(1 for _, ok, _ in results if ok)
    print("\n==== %d/%d PASS ====" % (passed, len(results)))
    return 0 if passed == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())
