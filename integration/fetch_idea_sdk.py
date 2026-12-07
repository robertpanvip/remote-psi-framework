#!/usr/bin/env python3
"""并发分段下载 IntelliJ IDEA Community SDK (ideaIC zip)。

直链 CloudFront 支持 HTTP Range，用 16 线程分段拉取后合并。
用于 Phase 3/4 真实编译 PSI 适配层（不使用 mock 替代 IntelliJ API）。

版本可通过环境变量 IDEA_VERSION 指定（默认 2026.2，build 262）。
下载目标：https://d2cico3c979uwg.cloudfront.net/com/jetbrains/intellij/idea/ideaIC/<ver>/ideaIC-<ver>.zip
 TOTAL 通过 HEAD 请求动态获取，避免硬编码导致版本切换后大小不符。
"""
import os
import sys
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed

VERSION = os.environ.get("IDEA_VERSION", "2026.2")
URL = (
    "https://d2cico3c979uwg.cloudfront.net/com/jetbrains/intellij/idea/"
    f"ideaIC/{VERSION}/ideaIC-{VERSION}.zip"
)
ART = "/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
OUT = f"{ART}/ideaIC-{VERSION}.zip"
PARTS = 16


def probe_size() -> int:
    req = urllib.request.Request(URL, method="HEAD")
    with urllib.request.urlopen(req, timeout=60) as resp:
        n = int(resp.headers["Content-Length"])
    return n


def fetch(part: int, total: int, chunk: int) -> tuple:
    start = part * chunk
    end = min(start + chunk, total) - 1
    partfile = f"{OUT}.part{part}"
    if os.path.exists(partfile) and os.path.getsize(partfile) == end - start + 1:
        return part, os.path.getsize(partfile), "cached"
    last = None
    for attempt in range(4):
        try:
            req = urllib.request.Request(URL, headers={"Range": f"bytes={start}-{end}"})
            with urllib.request.urlopen(req, timeout=60) as resp, open(partfile, "wb") as f:
                while True:
                    buf = resp.read(1 << 20)
                    if not buf:
                        break
                    f.write(buf)
            sz = os.path.getsize(partfile)
            if sz != end - start + 1:
                raise IOError(f"size mismatch {sz} != {end-start+1}")
            return part, sz, "ok"
        except Exception as e:  # noqa
            last = e
            time.sleep(1 + attempt)
    raise RuntimeError(f"part {part} failed: {last}")


def main():
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    total = probe_size()
    chunk = (total + PARTS - 1) // PARTS
    print(f"IDEA_VERSION={VERSION} downloading {total} bytes in {PARTS} parts -> {OUT}", flush=True)
    t0 = time.time()
    with ThreadPoolExecutor(max_workers=PARTS) as ex:
        futs = [ex.submit(fetch, i, total, chunk) for i in range(PARTS)]
        done = 0
        for fu in as_completed(futs):
            p, sz, st = fu.result()
            done += sz
            print(f"  part {p:2d}: {sz:>10} B ({st})  {done*100//total}%", flush=True)
    with open(OUT, "wb") as out:
        for i in range(PARTS):
            with open(f"{OUT}.part{i}", "rb") as f:
                while True:
                    buf = f.read(1 << 20)
                    if not buf:
                        break
                    out.write(buf)
    actual = os.path.getsize(OUT)
    print(f"merged: {actual} B (expected {total}) in {time.time()-t0:.1f}s", flush=True)
    if actual != total:
        sys.exit("SIZE MISMATCH")
    print("DOWNLOAD_OK", flush=True)


if __name__ == "__main__":
    main()
