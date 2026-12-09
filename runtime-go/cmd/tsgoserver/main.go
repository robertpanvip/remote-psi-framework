// tsgoserver 是 TypeScript 7 / tsgo 的 Remote PSI 后端进程。
//
// 它内部拉起 tsc --lsp --stdio，把 tsgo 的编辑器能力翻译成：
//   - 不可变 Snapshot（PSI 基础树）
//   - DIAGNOSE / DEFINITION / REFERENCES / RENAME / COMPLETE 语义 RPC
//
// IDEA 侧仍只通过 SnapshotReader + SemanticRpcClient 消费 PSI，不感知 LSP。
package main

import (
	"bufio"
	"encoding/json"
	"flag"
	"fmt"
	"net"
	"os"
	"strings"
	"time"

	"remote-psi/runtime-go/tsgo"
)

// flexUint64 接受 JSON number 或十进制字符串，避免 64 位有符号溢出。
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
	Op                string     `json:"op"`
	DocumentID        flexUint64 `json:"documentId"`
	SnapshotID        flexUint64 `json:"snapshotId"`
	Version           flexUint64 `json:"version"`
	// ExpectedVersion：调用方断言的文档版本（0 = 不校验）。
	// 语义操作（DIAGNOSE/DEFINITION/REFERENCES/RESOLVE/FIND_USAGES/RENAME/COMPLETE）
	// 在 ExpectedVersion > 0 时先与文档当前版本比对，过期请求直接拒绝（整改 P1-6）。
	ExpectedVersion   flexUint64 `json:"expectedVersion"`
	URI               string     `json:"uri"`
	Text              string     `json:"text"`
	OffsetUtf16       int        `json:"offsetUtf16"`
	NodeID            flexUint64 `json:"nodeId"`
	NewName           string     `json:"newName"`
	IncludeDeclaration bool      `json:"includeDeclaration"`
}

type response struct {
	OK           bool                  `json:"ok"`
	Error        string                `json:"error,omitempty"`
	DocumentID   uint64                `json:"documentId,omitempty"`
	SnapshotID   uint64                `json:"snapshotId,omitempty"`
	Version      uint64                `json:"version,omitempty"`
	SnapshotPath string                `json:"snapshotPath,omitempty"`
	NodeCount    int                   `json:"nodeCount,omitempty"`
	LanguageID   uint32                `json:"languageId,omitempty"`
	Diagnostics  []tsgo.DiagnosticOut  `json:"diagnostics,omitempty"`
	Definition   *tsgo.DefinitionOut   `json:"definition,omitempty"`
	References   []tsgo.ReferenceOut   `json:"references,omitempty"`
	TargetNodeID uint64                `json:"targetNodeId,omitempty"`
	Usages       []uint64              `json:"usages,omitempty"`
	Edits        []tsgo.TextEditOut    `json:"edits,omitempty"`
	Completions  []tsgo.CompletionOut  `json:"completions,omitempty"`
	SemanticTokens []tsgo.SemanticTokenOut `json:"semanticTokens,omitempty"`
	Hover        *tsgo.HoverOut        `json:"hover,omitempty"`
	ElapsedMs    int64                 `json:"elapsedMs,omitempty"`
}

type server struct {
	svc *tsgo.Service
}

func (s *server) dispatch(c *command) response {
	start := time.Now()
	// 语义操作版本校验（整改 P1-6）：调用方携带 expectedVersion 且 >0 时，
	// 与文档当前版本不一致的过期请求直接拒绝——不执行 LSP 调用、不返回结果。
	switch c.Op {
	case "DIAGNOSE", "DEFINITION", "REFERENCES", "RESOLVE", "FIND_USAGES", "RENAME", "COMPLETE", "SEMANTIC_TOKENS", "HOVER":
		if ev := c.ExpectedVersion.u64(); ev > 0 {
			d := s.snapshotMeta(c.URI)
			if d.version != ev {
				return response{OK: false,
					Error:     fmt.Sprintf("stale request: expected version %d, document at %d", ev, d.version),
					ElapsedMs: elapsed(start)}
			}
		}
	}
	switch c.Op {
	case "OPEN_DOCUMENT":
		res, err := s.svc.OpenDocument(c.URI, c.Text, c.Version.u64(), c.SnapshotID.u64(), c.DocumentID.u64())
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return response{
			OK:           true,
			DocumentID:   res.DocumentID,
			SnapshotID:   res.SnapshotID,
			Version:      res.Version,
			SnapshotPath: res.SnapshotPath,
			NodeCount:    res.NodeCount,
			LanguageID:   res.LanguageID,
			ElapsedMs:    elapsed(start),
		}
	case "DIAGNOSE":
		items, err := s.svc.Diagnose(c.URI)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			Diagnostics: items, ElapsedMs: elapsed(start)}
	case "DEFINITION":
		def, err := s.svc.Definition(c.URI, c.OffsetUtf16)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			Definition: def, ElapsedMs: elapsed(start)}
	case "REFERENCES":
		refs, err := s.svc.References(c.URI, c.OffsetUtf16, c.IncludeDeclaration)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			References: refs, ElapsedMs: elapsed(start)}
	case "RESOLVE":
		target, err := s.svc.ResolveNodeID(c.URI, c.NodeID.u64())
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			TargetNodeID: target, ElapsedMs: elapsed(start)}
	case "FIND_USAGES":
		usages, err := s.svc.FindUsagesNodeID(c.URI, c.NodeID.u64(), c.IncludeDeclaration)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			Usages: usages, ElapsedMs: elapsed(start)}
	case "RENAME":
		edits, err := s.svc.RenameNodeID(c.URI, c.NodeID.u64(), c.NewName)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			Edits: edits, ElapsedMs: elapsed(start)}
	case "COMPLETE":
		items, err := s.svc.Complete(c.URI, c.OffsetUtf16)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			Completions: items, ElapsedMs: elapsed(start)}
	case "SEMANTIC_TOKENS":
		tokens, err := s.svc.SemanticTokens(c.URI)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			SemanticTokens: tokens, ElapsedMs: elapsed(start)}
	case "HOVER":
		hover, err := s.svc.Hover(c.URI, c.OffsetUtf16)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			Hover: hover, ElapsedMs: elapsed(start)}
	case "SNAPSHOT_PATH":
		path, err := s.svc.SnapshotPathForUri(c.URI)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		d := s.snapshotMeta(c.URI)
		return response{OK: true, SnapshotID: d.snapshotID, Version: d.version,
			SnapshotPath: path, ElapsedMs: elapsed(start)}
	case "SHUTDOWN":
		return response{OK: true}
	default:
		return response{OK: false, Error: "unknown op: " + c.Op}
	}
}

type snapshotMeta struct {
	snapshotID uint64
	version    uint64
}

func (s *server) snapshotMeta(uri string) snapshotMeta {
	meta, err := s.svc.Meta(uri)
	if err != nil {
		return snapshotMeta{}
	}
	return snapshotMeta{snapshotID: meta.SnapshotID, version: meta.Version}
}

func elapsed(t time.Time) int64 { return time.Since(t).Milliseconds() }

func main() {
	port := flag.Int("port", 0, "TCP port (0 = auto-assign)")
	tsc := flag.String("tsc", "", "path to tsc/tsgo binary (required)")
	out := flag.String("out", "", "snapshot output dir (required)")
	root := flag.String("root", "file:///tmp/tsgo-e2e", "LSP workspace root URI")
	flag.Parse()

	if *tsc == "" || *out == "" {
		fmt.Fprintln(os.Stderr, "-tsc and -out are required")
		os.Exit(2)
	}
	svc, err := tsgo.NewService(*tsc, *out, *root)
	if err != nil {
		fmt.Fprintln(os.Stderr, "init tsgo service:", err)
		os.Exit(1)
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", *port))
	if err != nil {
		fmt.Fprintln(os.Stderr, "listen:", err)
		os.Exit(1)
	}
	defer ln.Close()
	fmt.Printf("PORT %d\n", ln.Addr().(*net.TCPAddr).Port)
	_ = os.Stdout.Sync()

	srv := &server{svc: svc}
	for {
		conn, err := ln.Accept()
		if err != nil {
			fmt.Fprintln(os.Stderr, "accept:", err)
			continue
		}
		go handleConn(conn, srv)
	}
}

func handleConn(conn net.Conn, srv *server) {
	defer conn.Close()
	reader := bufio.NewReader(conn)
	writer := bufio.NewWriter(conn)
	for {
		line, err := reader.ReadString('\n')
		if err != nil {
			return
		}
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		var c command
		if err := json.Unmarshal([]byte(line), &c); err != nil {
			send(writer, response{OK: false, Error: "bad json: " + err.Error()})
			continue
		}
		if c.Op == "SHUTDOWN" {
			send(writer, response{OK: true})
			return
		}
		send(writer, srv.dispatch(&c))
	}
}

func send(w *bufio.Writer, r response) {
	b, _ := json.Marshal(r)
	_, _ = w.Write(b)
	_ = w.WriteByte('\n')
	_ = w.Flush()
}
