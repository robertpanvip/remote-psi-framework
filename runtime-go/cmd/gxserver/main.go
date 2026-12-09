// gxserver 是 GX 语言（.gx）的 Remote PSI 后端进程。
//
// 与 tsgoserver 不同，它不拉起外部 LSP：语言语义全部来自 gox-core 统一核心
// （gxcore.Parse/Analyze/Query），本进程只负责：
//   - 发布不可变 Snapshot（PSI 基础树，languageId=6）
//   - 物化精确语义边（refToDef/defToRefs）到 semantic.Table
//   - 暴露 by-ID 主路径（RESOLVE/FIND_USAGES/RENAME/HOVER_BY_ID）与
//     位置兜底路径（DEFINITION/HOVER/REFERENCES，0 基 line+byteCol）
//
// IDEA 侧只通过 SnapshotReader + SemanticRpcClient 消费，不感知 gxcore。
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

	"remote-psi/runtime-go/gx"
	"remote-psi/runtime-go/semantic"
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
	Op        string     `json:"op"`
	DocumentID flexUint64 `json:"documentId"`
	SnapshotID flexUint64 `json:"snapshotId"`
	Version    flexUint64 `json:"version"`
	// ExpectedVersion：调用方断言的文档版本（0 = 不校验）。语义操作过期直接拒绝。
	ExpectedVersion flexUint64 `json:"expectedVersion"`
	URI             string     `json:"uri"`
	Text            string     `json:"text"`
	// 位置兜底路径用 0 基 line + byteCol；by-ID 路径用 NodeID。
	Line   int        `json:"line"`
	ByteCol int       `json:"byteCol"`
	NodeID flexUint64 `json:"nodeId"`
	NewName string    `json:"newName"`
}

type response struct {
	OK           bool                     `json:"ok"`
	Error        string                   `json:"error,omitempty"`
	DocumentID   uint64                   `json:"documentId,omitempty"`
	SnapshotID   uint64                   `json:"snapshotId,omitempty"`
	Version      uint64                   `json:"version,omitempty"`
	SnapshotPath string                   `json:"snapshotPath,omitempty"`
	NodeCount    int                      `json:"nodeCount,omitempty"`
	LanguageID   uint32                   `json:"languageId,omitempty"`
	Definition   *gx.DefOut               `json:"definition,omitempty"`
	Hover        *gx.HoverOut             `json:"hover,omitempty"`
	References   []gx.RefOut              `json:"references,omitempty"`
	Usages       []uint64                 `json:"usages,omitempty"`
	TargetNodeID uint64                   `json:"targetNodeId,omitempty"`
	Edits        []gx.TextEditOut         `json:"edits,omitempty"`
	SemanticTokens []semantic.SemanticToken `json:"semanticTokens,omitempty"`
	ElapsedMs    int64                    `json:"elapsedMs,omitempty"`
}

type server struct {
	svc *gx.Service
}

// semanticOps 是需要版本校验的语义操作集合。
var semanticOps = map[string]bool{
	"DEFINITION": true, "REFERENCES": true, "RESOLVE": true,
	"FIND_USAGES": true, "RENAME": true, "HOVER": true,
	"HOVER_BY_ID": true, "SEMANTIC_TOKENS": true,
}

func (s *server) dispatch(c *command) response {
	start := time.Now()
	// 版本校验：调用方携带 expectedVersion 且 >0 时，与文档当前版本不一致即拒绝。
	if semanticOps[c.Op] {
		if ev := c.ExpectedVersion.u64(); ev > 0 {
			m, err := s.svc.Meta(c.URI)
			if err != nil {
				return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
			}
			if m.Version != ev {
				return response{OK: false,
					Error: fmt.Sprintf("stale request: expected version %d, document at %d", ev, m.Version),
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
			OK: true, DocumentID: res.DocumentID, SnapshotID: res.SnapshotID,
			Version: res.Version, SnapshotPath: res.SnapshotPath,
			NodeCount: res.NodeCount, LanguageID: res.LanguageID, ElapsedMs: elapsed(start),
		}
	case "RESOLVE":
		def, err := s.svc.ResolveNodeID(c.URI, c.NodeID.u64())
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		m, _ := s.svc.Meta(c.URI)
		return withMeta(response{OK: true, Definition: def, ElapsedMs: elapsed(start)}, m)
	case "FIND_USAGES":
		ids, err := s.svc.FindUsagesNodeID(c.URI, c.NodeID.u64())
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		m, _ := s.svc.Meta(c.URI)
		return withMeta(response{OK: true, Usages: ids, ElapsedMs: elapsed(start)}, m)
	case "RENAME":
		edits, err := s.svc.RenameNodeID(c.URI, c.NodeID.u64(), c.NewName)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		m, _ := s.svc.Meta(c.URI)
		return withMeta(response{OK: true, Edits: edits, ElapsedMs: elapsed(start)}, m)
	case "HOVER_BY_ID":
		h, err := s.svc.HoverNodeID(c.URI, c.NodeID.u64())
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		m, _ := s.svc.Meta(c.URI)
		return withMeta(response{OK: true, Hover: h, ElapsedMs: elapsed(start)}, m)
	case "DEFINITION":
		def, err := s.svc.Definition(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		m, _ := s.svc.Meta(c.URI)
		return withMeta(response{OK: true, Definition: def, ElapsedMs: elapsed(start)}, m)
	case "HOVER":
		h, err := s.svc.Hover(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		m, _ := s.svc.Meta(c.URI)
		return withMeta(response{OK: true, Hover: h, ElapsedMs: elapsed(start)}, m)
	case "REFERENCES":
		refs, err := s.svc.References(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		m, _ := s.svc.Meta(c.URI)
		return withMeta(response{OK: true, References: refs, ElapsedMs: elapsed(start)}, m)
	case "SEMANTIC_TOKENS":
		tokens, err := s.svc.SemanticTokens(c.URI)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		m, _ := s.svc.Meta(c.URI)
		return withMeta(response{OK: true, SemanticTokens: tokens, ElapsedMs: elapsed(start)}, m)
	case "SNAPSHOT_PATH":
		m, err := s.svc.Meta(c.URI)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return response{OK: true, SnapshotPath: m.SnapshotPath, SnapshotID: m.SnapshotID,
			Version: m.Version, ElapsedMs: elapsed(start)}
	case "SHUTDOWN":
		return response{OK: true}
	default:
		return response{OK: false, Error: "unknown op: " + c.Op}
	}
}

func withMeta(r response, m *gx.DocMeta) response {
	if m != nil {
		r.SnapshotID, r.Version = m.SnapshotID, m.Version
	}
	return r
}

func elapsed(t time.Time) int64 { return time.Since(t).Milliseconds() }

func main() {
	port := flag.Int("port", 0, "TCP port (0 = auto-assign)")
	out := flag.String("out", "", "snapshot output dir (required)")
	flag.Parse()

	if *out == "" {
		fmt.Fprintln(os.Stderr, "-out is required")
		os.Exit(2)
	}
	svc := gx.NewService(*out)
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
