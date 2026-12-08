// semanticserver 是 Phase 7 的语义 RPC 服务进程（独立进程）。
//
// 与之前 line-JSON over stdin/stdout 不同，这里使用本地 TCP 控制通道
// （Phase 7 目标）：监听 127.0.0.1:<port>，每条连接 line-JSON 请求/响应。
// 支持 RESOLVE / FIND_USAGES / RENAME，响应携带 snapshotId + documentVersion，
// 供 Java 客户端丢弃过期结果。
package main

import (
	"bufio"
	"encoding/json"
	"flag"
	"fmt"
	"net"
	"os"
	"strings"
	"sync"

	"remote-psi/runtime-go/semantic"
	"remote-psi/runtime-go/tree"
)

// flexUint64 接受 JSON number 或十进制字符串（Java 用无符号字符串传 nodeId，
// 避免 64 位有符号溢出）。
type flexUint64 uint64

func (v *flexUint64) UnmarshalJSON(b []byte) error {
	s := strings.TrimSpace(string(b))
	if len(s) >= 2 && s[0] == '"' && s[len(s)-1] == '"' {
		s = s[1 : len(s)-1]
	}
	var n uint64
	if _, err := fmt.Sscanf(s, "%d", &n); err != nil {
		return fmt.Errorf("invalid uint64 %q: %w", s, err)
	}
	*v = flexUint64(n)
	return nil
}

func (v flexUint64) u64() uint64 { return uint64(v) }

type command struct {
	Op              string `json:"op"`
	DocumentID      flexUint64 `json:"documentId"`
	SnapshotID      flexUint64 `json:"snapshotId"`
	Version         flexUint64 `json:"version"`
	Source          string `json:"source"`
	NodeID          flexUint64 `json:"nodeId"`
	NewName         string `json:"newName"`
	Name            string `json:"name"`          // 投影索引按名查询
	NodeIDs         []flexUint64 `json:"nodeIds"` // 批量 resolve
}

type symbolJSON struct {
	NodeID uint64 `json:"nodeId"`
	Name   string `json:"name"`
	Kind   int    `json:"kind"`
}

type response struct {
	OK              bool                `json:"ok"`
	Error           string              `json:"error,omitempty"`
	SnapshotID      uint64              `json:"snapshotId"`
	Version         uint64              `json:"version"`
	TargetNodeID    uint64              `json:"targetNodeId,omitempty"`
	Targets         []uint64            `json:"targets,omitempty"`   // 批量
	Usages          []uint64            `json:"usages,omitempty"`
	Edits           []semantic.TextEdit `json:"edits,omitempty"`
	Symbols         []symbolJSON        `json:"symbols,omitempty"`
	SemanticTokens  []semantic.SemanticToken `json:"semanticTokens,omitempty"`
	// Phase 11 投影索引字段
	Generation      uint64              `json:"generation,omitempty"`
	ProjectEntries  []semantic.SymbolRef `json:"projectEntries,omitempty"`
	TargetDocumentID uint64             `json:"targetDocumentId,omitempty"`
	UsageRefs       []semantic.SymbolRef `json:"usageRefs,omitempty"`
	Name            string              `json:"name,omitempty"`
}

// docState 是单个 document 的当前 Snapshot + 符号表。
type docState struct {
	snapshotID uint64
	version    uint64
	table      *semantic.Table
}

type server struct {
	mu      sync.RWMutex
	docs    map[uint64]*docState
	project *semantic.ProjectIndex // Phase 11 跨文档投影索引（Go 权威）
}

func (s *server) dispatch(c *command) response {
	switch c.Op {
	case "OPEN":
		parsed := tree.Parse(c.Source)
		tbl, err := semantic.Build(parsed, c.SnapshotID.u64(), c.Version.u64())
		if err != nil { return response{OK: false, Error: "build symbols: " + err.Error()} }
		s.mu.Lock()
		s.docs[c.DocumentID.u64()] = &docState{snapshotID: c.SnapshotID.u64(), version: c.Version.u64(), table: tbl}
		// 同步注册到跨文档投影索引；换代使 generation 自增。
		s.project.Put(c.DocumentID.u64(), tbl)
		gen := s.project.Generation()
		s.mu.Unlock()
		return response{OK: true, SnapshotID: c.SnapshotID.u64(), Version: c.Version.u64(), Generation: gen}

	case "RESOLVE":
		s.mu.RLock()
		d := s.docs[c.DocumentID.u64()]
		if d == nil { s.mu.RUnlock(); return response{OK: false, Error: "document not open"} }
		target := d.table.Resolve(c.NodeID.u64())
		sid, ver := d.snapshotID, d.version
		s.mu.RUnlock()
		return response{OK: true, SnapshotID: sid, Version: ver, TargetNodeID: target}

	case "BATCH_RESOLVE":
		s.mu.RLock()
		d := s.docs[c.DocumentID.u64()]
		if d == nil { s.mu.RUnlock(); return response{OK: false, Error: "document not open"} }
		targets := make([]uint64, 0, len(c.NodeIDs))
		for _, id := range c.NodeIDs { targets = append(targets, d.table.Resolve(id.u64())) }
		sid, ver := d.snapshotID, d.version
		s.mu.RUnlock()
		return response{OK: true, SnapshotID: sid, Version: ver, Targets: targets}

	case "FIND_USAGES":
		s.mu.RLock()
		d := s.docs[c.DocumentID.u64()]
		if d == nil { s.mu.RUnlock(); return response{OK: false, Error: "document not open"} }
		usages := d.table.FindUsages(c.NodeID.u64())
		sid, ver := d.snapshotID, d.version
		s.mu.RUnlock()
		return response{OK: true, SnapshotID: sid, Version: ver, Usages: usages}

	case "RENAME":
		s.mu.RLock()
		d := s.docs[c.DocumentID.u64()]
		if d == nil { s.mu.RUnlock(); return response{OK: false, Error: "document not open"} }
		edits, err := d.table.Rename(c.NodeID.u64(), c.NewName)
		sid, ver := d.snapshotID, d.version
		s.mu.RUnlock()
		if err != nil { return response{OK: false, Error: err.Error(), SnapshotID: sid, Version: ver} }
		return response{OK: true, SnapshotID: sid, Version: ver, Edits: edits}

	case "SYMBOLS":
		s.mu.RLock()
		d := s.docs[c.DocumentID.u64()]
		if d == nil { s.mu.RUnlock(); return response{OK: false, Error: "document not open"} }
		syms := d.table.Symbols()
		out := make([]symbolJSON, 0, len(syms))
		for _, sym := range syms {
			out = append(out, symbolJSON{NodeID: sym.NodeID, Name: sym.Name, Kind: sym.Kind})
		}
		sid, ver := d.snapshotID, d.version
		s.mu.RUnlock()
		return response{OK: true, SnapshotID: sid, Version: ver, Symbols: out}

	case "SEMANTIC_TOKENS":
		s.mu.RLock()
		d := s.docs[c.DocumentID.u64()]
		if d == nil { s.mu.RUnlock(); return response{OK: false, Error: "document not open"} }
		tokens := d.table.SemanticTokens()
		sid, ver := d.snapshotID, d.version
		s.mu.RUnlock()
		return response{OK: true, SnapshotID: sid, Version: ver, SemanticTokens: tokens}

	// ---- Phase 11：跨文档投影索引（Java 一次性拉走，本地零 RPC 查询）----
	case "PROJECT_GENERATION":
		s.mu.RLock()
		gen := s.project.Generation()
		n := s.project.DocumentCount()
		s.mu.RUnlock()
		return response{OK: true, Generation: gen, SnapshotID: uint64(n)} // SnapshotID 复用为文档数（诊断）

	case "PROJECT_SNAPSHOT":
		s.mu.RLock()
		snap := s.project.Snapshot()
		s.mu.RUnlock()
		return response{OK: true, Generation: snap.Generation, ProjectEntries: snap.Entries}

	case "PROJECT_LOOKUP":
		s.mu.RLock()
		refs := s.project.Lookup(c.Name)
		gen := s.project.Generation()
		s.mu.RUnlock()
		return response{OK: true, Generation: gen, UsageRefs: refs}

	case "PROJECT_RESOLVE":
		s.mu.RLock()
		td, tn, ok := s.project.Resolve(c.DocumentID.u64(), c.NodeID.u64())
		gen := s.project.Generation()
		s.mu.RUnlock()
		if !ok { return response{OK: true, Generation: gen} }
		return response{OK: true, Generation: gen, TargetDocumentID: td, TargetNodeID: tn}

	case "PROJECT_FIND_USAGES":
		s.mu.RLock()
		refs := s.project.FindUsages(c.DocumentID.u64(), c.NodeID.u64())
		gen := s.project.Generation()
		s.mu.RUnlock()
		return response{OK: true, Generation: gen, UsageRefs: refs}

	case "PROJECT_REMOVE":
		s.mu.Lock()
		s.project.Remove(c.DocumentID.u64())
		gen := s.project.Generation()
		s.mu.Unlock()
		return response{OK: true, Generation: gen}

	default:
		return response{OK: false, Error: "unknown op: " + c.Op}
	}
}

func main() {
	port := flag.Int("port", 0, "TCP port (0 = auto-assign, printed to stdout)")
	flag.Parse()
	srv := &server{docs: make(map[uint64]*docState), project: semantic.NewProjectIndex()}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", *port))
	if err != nil { fmt.Fprintln(os.Stderr, "listen:", err); os.Exit(1) }
	defer ln.Close()
	// 打印实际端口，供测试客户端连接（首行 "PORT <n>"）
	fmt.Printf("PORT %d\n", ln.Addr().(*net.TCPAddr).Port)
	_ = os.Stdout.Sync()

	for {
		conn, err := ln.Accept()
		if err != nil { fmt.Fprintln(os.Stderr, "accept:", err); continue }
		go handleConn(conn, srv)
	}
}

func handleConn(conn net.Conn, srv *server) {
	defer conn.Close()
	reader := bufio.NewReader(conn)
	writer := bufio.NewWriter(conn)
	for {
		line, err := reader.ReadString('\n')
		if err != nil { return }
		line = strings.TrimSpace(line)
		if line == "" { continue }
		var c command
		if err := json.Unmarshal([]byte(line), &c); err != nil {
			send(writer, response{OK: false, Error: "bad json: " + err.Error()})
			continue
		}
		if c.Op == "SHUTDOWN" { send(writer, response{OK: true}); return }
		send(writer, srv.dispatch(&c))
	}
}

func send(w *bufio.Writer, r response) {
	b, _ := json.Marshal(r)
	_, _ = w.Write(b)
	_ = w.WriteByte('\n')
	_ = w.Flush()
}
