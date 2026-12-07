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

	"remote-psi/runtime-go/document"
	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/snapshot"
	"remote-psi/runtime-go/tree"
)

// shmCommand / shmResponse 复用 documentserver 的 line-JSON 命令契约（Phase 6）。
type shmEdit struct {
	StartUtf16  uint32 `json:"startUtf16"`
	EndUtf16    uint32 `json:"endUtf16"`
	Replacement string `json:"replacement"`
}

type shmCommand struct {
	Op         string    `json:"op"`
	SessionID  uint64    `json:"sessionId"`
	DocumentID uint64    `json:"documentId"`
	TreeID     uint64    `json:"treeId"`
	Version    uint64    `json:"version"`
	SnapshotID uint64    `json:"snapshotId"`
	Source     string    `json:"source"`
	Edits      []shmEdit `json:"edits"`
	RequestID  uint64    `json:"requestId"`
}

type shmResponse struct {
	OK         bool   `json:"ok"`
	Error      string `json:"error,omitempty"`
	Version    uint64 `json:"version,omitempty"`
	SnapshotID uint64 `json:"snapshotId,omitempty"`
	ActiveSlot uint64 `json:"activeSlot,omitempty"`
	SourceText string `json:"sourceText,omitempty"`
	SourceU16  uint32 `json:"sourceUtf16Length,omitempty"`
	NodeCount  uint64 `json:"nodeCount,omitempty"`
	Reused     int    `json:"reused,omitempty"`
	Added      int    `json:"added,omitempty"`
	Removed    int    `json:"removed,omitempty"`
}

// shmSession 保存命令模式下的权威文档状态（与 documentserver.documentSession 等价）。
type shmSession struct {
	source     string
	version    uint64
	treeID     uint64
	snapshotID uint64
	idSet      map[uint64]bool
}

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
	commands := flag.Bool("commands", false, "enable SPSC command rings (Java→Go request / Go→Java response)")
	cmdRingBytes := flag.Int("cmd-ring", 1<<16, "command ring data capacity (rounded to pow2)")
	flag.Parse()

	// 64KB/slot 足够 demo 源码；64 slot × 64KB = 4MB arena，避免 /dev/shm 默认 64MB 上限。
	// 命令模式追加一对 SPSC 环；非命令模式走旧 CreateArena（零命令区，现有验证零回归）。
	cmdCap := 0
	if *commands {
		cmdCap = *cmdRingBytes
	}
	w, err := shm.CreateArenaWithCommands(*arena, *slots, 64<<10, cmdCap)
	if err != nil {
		fmt.Fprintln(os.Stderr, "create arena:", err)
		os.Exit(1)
	}

	if *commands {
		runCommandMode(w, *docID, *snapBase)
		return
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

// ---------------- 命令模式（Phase 10 第二阶段②）----------------

// runCommandMode 先发布初始代，再进入命令消费循环：
// Java 写请求环 → Go 解析/dispatch → 写结果环。命令处理与快照发布同进程，
// 复用既有 documentserver 的编辑/解析/发布逻辑，不引入第二套语义协议。
func runCommandMode(w *shm.Writer, docID, snapBase uint64) {
	var session *shmSession
	nextSlot := uint64(0)
	published := 0

	// 发布辅助：构建 Snapshot v2 → SanityCheck → 选未 pin 的 slot 原子发布。
	publish := func(src string, version, sid uint64) (uint64, error) {
		parsed := tree.Parse(src)
		lnodes := make([]snapshot.LogicalNode, 0, len(parsed.Nodes))
		for _, n := range parsed.Nodes {
			lnodes = append(lnodes, snapshot.LogicalNode{
				NodeID: n.NodeID, TypeID: n.TypeID, Flags: n.Flags,
				ParentID: n.ParentID, Name: n.Name,
				StartByte: n.StartByte, EndByte: n.EndByte,
			})
		}
		data, err := snapshot.Build(&snapshot.BuilderInput{
			SessionID: 1, DocumentID: docID, TreeID: 9301,
			SnapshotID: sid, DocumentVersion: version,
			SourceText: src, Nodes: lnodes, LanguageID: 1, ParserVersion: 1,
		})
		if err != nil {
			return 0, err
		}
		if err := snapshot.SanityCheck(data); err != nil {
			return 0, err
		}
		for {
			used, err := w.Publish(nextSlot, sid, data)
			if err == nil {
				nextSlot = (used + 1) % w.SlotCount()
				published++
				return used, nil
			}
			fmt.Fprintln(os.Stderr, "publish waiting for slot release:", err)
			time.Sleep(100 * time.Millisecond)
		}
	}

	// 初始代（version 1）：让 Java attach 时即有可发布的 snapshot。
	initSrc := "func initial(x) { return x; }"
	initParsed := tree.Parse(initSrc)
	if _, err := publish(initSrc, 1, snapBase); err != nil {
		fmt.Fprintln(os.Stderr, "initial publish:", err)
		os.Exit(1)
	}
	session = &shmSession{
		source: initSrc, version: 1, treeID: 9301, snapshotID: snapBase,
		idSet: initParsed.IDSet(),
	}
	fmt.Printf("COMMAND-READY cmdRing=%t snap=%d\n", w.CommandRing() != nil, snapBase)
	_ = os.Stdout.Sync()

	req, resp := w.CommandRing(), w.ResponseRing()
	for {
		requestID, payload, ok := req.TryRead()
		if !ok {
			time.Sleep(time.Millisecond) // 空闲退避；保持亚毫秒级响应
			continue
		}
		var c shmCommand
		if err := json.Unmarshal(payload, &c); err != nil {
			sendResult(resp, requestID, shmResponse{OK: false, Error: "bad json: " + err.Error()})
			continue
		}
		out := dispatchShm(session, &c, publish)
		sendResult(resp, requestID, out)
		if c.Op == "SHUTDOWN" {
			_ = w.Unlink()
			_ = w.Close()
			fmt.Println("DONE")
			return
		}
	}
}

func sendResult(resp *shm.Ring, requestID uint64, out shmResponse) {
	b, err := json.Marshal(out)
	if err != nil {
		b = []byte(`{"ok":false,"error":"marshal failed"}`)
	}
	// 环满时退避重试（背压；不应在单请求单响应场景下发生）
	for !resp.TryWrite(requestID, b) {
		time.Sleep(time.Millisecond)
	}
}

// dispatchShm 处理一条命令。publish 为闭包（捕获 w/session 状态）。
func dispatchShm(s *shmSession, c *shmCommand, publish func(string, uint64, uint64) (uint64, error)) shmResponse {
	switch c.Op {
	case "PING":
		return shmResponse{OK: true, SourceText: "PONG"}
	case "QUERY_DOCUMENT":
		return shmResponse{OK: true, Version: s.version, SnapshotID: s.snapshotID,
			SourceText: s.source, SourceU16: uint32(document.Utf16Length(s.source)),
			NodeCount: uint64(len(s.idSet))}
	case "OPEN_DOCUMENT":
		// 命令模式只有一个权威文档；OPEN 用 source 全量替换并重置版本基线。
		parsed := tree.Parse(c.Source)
		s.source, s.version, s.treeID, s.snapshotID = c.Source, c.Version, c.TreeID, c.SnapshotID
		s.idSet = parsed.IDSet()
		return shmResponse{OK: true, Version: s.version, SnapshotID: s.snapshotID,
			SourceU16: uint32(document.Utf16Length(s.source)), NodeCount: uint64(len(parsed.Nodes))}
	case "CHANGE_DOCUMENT":
		if c.Version <= s.version {
			return shmResponse{OK: false, Error: fmt.Sprintf("non-monotonic version %d <= %d", c.Version, s.version)}
		}
		edits := make([]document.TextEdit, 0, len(c.Edits))
		for _, e := range c.Edits {
			edits = append(edits, document.TextEdit{
				StartUtf16: e.StartUtf16, EndUtf16: e.EndUtf16, Replacement: e.Replacement,
			})
		}
		newSource, err := document.ApplyTextEdits(s.source, edits)
		if err != nil {
			return shmResponse{OK: false, Error: "apply edits: " + err.Error()}
		}
		parsed := tree.Parse(newSource)
		newIDs := parsed.IDSet()
		reused, added := 0, 0
		for id := range newIDs {
			if s.idSet[id] {
				reused++
			} else {
				added++
			}
		}
		removed := 0
		for id := range s.idSet {
			if !newIDs[id] {
				removed++
			}
		}
		newSnapID := s.snapshotID + 1
		activeSlot, err := publish(newSource, c.Version, newSnapID)
		if err != nil {
			return shmResponse{OK: false, Error: "publish: " + err.Error()}
		}
		s.source, s.version, s.snapshotID, s.idSet = newSource, c.Version, newSnapID, newIDs
		return shmResponse{OK: true, Version: s.version, SnapshotID: newSnapID,
			ActiveSlot: activeSlot, SourceText: newSource,
			SourceU16: uint32(document.Utf16Length(newSource)), NodeCount: uint64(len(newIDs)),
			Reused: reused, Added: added, Removed: removed}
	case "SHUTDOWN":
		return shmResponse{OK: true}
	default:
		return shmResponse{OK: false, Error: "unknown op: " + c.Op}
	}
}
