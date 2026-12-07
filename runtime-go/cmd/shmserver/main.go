// shmserver 是 SharedMemory Core 的"语言服务"demo 进程（Phase 10 第一阶段）：
// 解析源码 -> 构建不可变 Snapshot -> 轮转 slot 原子发布到 /dev/shm arena。
//
// 行为：
//   - 每代源码内容不同（可被读方逐代验证切换正确性）
//   - 发布后保持心跳；-hold ms 后正常退出（unlink arena）
//   - -crash-after K：发布完第 K 代后立即 SIGKILL 自己（模拟崩溃，无 unlink）
//   - expect JSON：每代的期望值（snapshotId/version/rootId/utf16 长度），供验证脚本比对
package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"syscall"
	"time"
	"unsafe"

	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/snapshot"
	"remote-psi/runtime-go/tree"
)

type expectedGen struct {
	GenIndex   int    `json:"gen"`
	SnapshotID uint64 `json:"snapshotId"`
	Version    uint64 `json:"version"`
	RootID     uint64 `json:"rootNodeId"`
	Source     string `json:"source"`
	SourceU16  uint32 `json:"sourceUtf16Length"`
	NodeCount  uint64 `json:"nodeCount"`
}

func main() {
	arena := flag.String("arena", "/dev/shm/remotepsi-demo", "arena file path")
	slots := flag.Int("slots", 4, "slot count in arena")
	gens := flag.Int("gens", 5, "number of generations to publish")
	intervalMs := flag.Int("interval", 60, "ms between publishes")
	holdMs := flag.Int("hold", 3000, "ms to hold (heartbeat) after last publish")
	crashAfter := flag.Int("crash-after", 0, "SIGKILL self after publishing gen K (0=off)")
	continuous := flag.Bool("continuous", false, "keep publishing after -gens generations (until killed)")
	snapBase := flag.Uint64("snapshot-base", 9200, "first snapshot id")
	docID := flag.Uint64("document", 9300, "document id")
	flag.Parse()

	// 64KB/slot 足够 demo 源码；64 slot × 64KB = 4MB arena，避免 /dev/shm 默认 64MB 上限
	w, err := shm.CreateArena(*arena, *slots, 64<<10)
	if err != nil {
		fmt.Fprintln(os.Stderr, "create arena:", err)
		os.Exit(1)
	}

	go func() { // 心跳
		for {
			w.Heartbeat()
			time.Sleep(200 * time.Millisecond)
		}
	}()

	var expect []expectedGen
	for g := 0; g < *gens || *continuous; g++ {
		src := fmt.Sprintf("func gen%d(arg%d) { return arg%d + %d; }", g, g, g, g)
		parsed := tree.Parse(src)
		lnodes := make([]snapshot.LogicalNode, 0, len(parsed.Nodes))
		for _, n := range parsed.Nodes {
			lnodes = append(lnodes, snapshot.LogicalNode{
				NodeID: n.NodeID, TypeID: n.TypeID, Flags: n.Flags,
				ParentID: n.ParentID, Name: n.Name,
				StartByte: n.StartByte, EndByte: n.EndByte,
			})
		}
		snapID := *snapBase + uint64(g)
		data, err := snapshot.Build(&snapshot.BuilderInput{
			SessionID: 1, DocumentID: *docID, TreeID: 9301,
			SnapshotID: snapID, DocumentVersion: uint64(g + 1),
			SourceText: src, Nodes: lnodes,
			LanguageID: 1, ParserVersion: 1,
		})
		if err != nil {
			fmt.Fprintln(os.Stderr, "build gen", g, ":", err)
			os.Exit(1)
		}
		if err := snapshot.SanityCheck(data); err != nil {
			fmt.Fprintln(os.Stderr, "sanity gen", g, ":", err)
			os.Exit(1)
		}
		var usedSlot uint64
		for {
			usedSlot, err = w.Publish(uint64(g%(*slots)), snapID, data)
			if err == nil {
				break
			}
			// 全部 slot 被读者 pin 住：等待租约释放，不静默覆写旧代 mmap
			if g%10 == 0 {
				fmt.Fprintln(os.Stderr, "publish waiting for slot release:", err)
			}
			time.Sleep(100 * time.Millisecond)
		}
		expect = append(expect, expectedGen{
			GenIndex: g, SnapshotID: snapID, Version: uint64(g + 1),
			RootID: parsed.Nodes[0].NodeID, Source: src,
			SourceU16: uint32(len([]rune(src))), NodeCount: uint64(len(parsed.Nodes)),
		})
		fmt.Printf("GEN %d slot=%d snapshotId=%d active=%d\n", g, usedSlot, snapID, w.AtomicActiveSlot())
		// 逐代输出期望值（崩溃注入时 stdout 缓冲可能丢失，逐行 Sync 保证已发布的代可被脚本比对）
		if eb, err := json.Marshal(expect[g]); err == nil {
			fmt.Printf("EXPECTGEN %s\n", eb)
			_ = os.Stdout.Sync()
		}
		if *crashAfter > 0 && g+1 == *crashAfter {
			// 崩溃注入：不 msync 终态、不 unlink，直接 SIGKILL —— 模拟真实崩溃残留
			fmt.Printf("CRASH-AT gen %d\n", g)
			syscall.Kill(os.Getpid(), syscall.SIGKILL)
			time.Sleep(time.Second) // 不可达兜底
		}
		time.Sleep(time.Duration(*intervalMs) * time.Millisecond)
	}

	// 输出期望值
	b, _ := json.MarshalIndent(expect, "", "  ")
	fmt.Printf("EXPECT-BEGIN\n%s\nEXPECT-END\n", b)

	// 观察窗口：保持心跳，给读方时间逐代验证
	time.Sleep(time.Duration(*holdMs) * time.Millisecond)

	// 正常退出：unlink arena（Linux：已映射读者不受影响，新读者无法 open）
	if err := w.Unlink(); err != nil {
		fmt.Fprintln(os.Stderr, "unlink:", err)
	}
	if err := w.Close(); err != nil {
		fmt.Fprintln(os.Stderr, "close:", err)
	}
	fmt.Println("DONE")
	_ = unsafe.Pointer(nil) // 保持 unsafe 导入（atomic 用到）
}
