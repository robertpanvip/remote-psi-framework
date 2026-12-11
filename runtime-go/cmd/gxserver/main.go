// gxserver 是 GX 语言（.gx）的 Remote PSI 语义后端进程。
//
// 与 tsgoserver 一样说 framework 的 line-JSON over TCP 协议（首行 PORT），
// 可被 dev.remotepsi.semantic.TcpSemanticRpcClient 直接消费——Kotlin 侧零改动
// 即可把 .gx 文档接到真实 GX 语义。区别：不拉外部 LSP，语义全部来自 gox-core
// 统一核心（gxcore.Parse/Analyze/Query），framework 只编码 Snapshot + 精确语义边。
//
// 对齐 TcpSemanticRpcClient 的 wire 契约（关键，勿随意改字段名）：
//
//	OPEN_DOCUMENT  {uri,text,documentId,snapshotId,version} -> ok
//	RESOLVE        {uri,nodeId,expectedVersion} -> ok,snapshotId,version,targetNodeId
//	FIND_USAGES    {documentId,nodeId}          -> ok,snapshotId,version,usages[]
//	RENAME         {uri,nodeId,newName,expectedVersion} -> ok,snapshotId,version,edits[]
//	HOVER          {uri,offsetUtf16,expectedVersion} -> ok,snapshotId,version,hover{contents,startUtf16,endUtf16}
//	SEMANTIC_TOKENS{uri,expectedVersion}        -> ok,snapshotId,version,semanticTokens[]
//	DIAGNOSE/COMPLETE -> ok,snapshotId,version,空数组（GX 当前不产出诊断/补全，保链路不报错）
//	SNAPSHOT_PATH  {uri} -> ok,snapshotPath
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
	Op              string     `json:"op"`
	DocumentID      flexUint64 `json:"documentId"`
	SnapshotID      flexUint64 `json:"snapshotId"`
	Version         flexUint64 `json:"version"`
	ExpectedVersion flexUint64 `json:"expectedVersion"`
	URI             string     `json:"uri"`
	Text            string     `json:"text"`
	ImportPath      string     `json:"importPath,omitempty"` // 所属包完整路径，区分同名包
	// 客户端 HOVER/COMPLETE 用 offsetUtf16；位置兜底 DEFINITION/REFERENCES 用 line/byteCol。
	OffsetUtf16 int        `json:"offsetUtf16"`
	Line        int        `json:"line"`
	ByteCol     int        `json:"byteCol"`
	NodeID      flexUint64 `json:"nodeId"`
	NewName     string     `json:"newName"`
}

// hoverOut 对齐客户端读取的 hover 对象：必须有 contents（Java 侧 String.valueOf）。
// 额外保留 name/typeText/doc 供诊断与富展示。
type hoverOut struct {
	Contents   string `json:"contents"`
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
	Name       string `json:"name,omitempty"`
	TypeText   string `json:"typeText,omitempty"`
	Doc        string `json:"doc,omitempty"`
	Role       int    `json:"role,omitempty"`
}

// symbolOut 对齐 TcpSemanticRpcClient.symbols() 读取的 {nodeId,name,kind}。
// kind: 1=定义, 2=引用（与 semantic.KindDefinition/KindReference 一致）。
type symbolOut struct {
	NodeID uint64 `json:"nodeId"`
	Name   string `json:"name"`
	Kind   int    `json:"kind"`
}

type response struct {
	OK             bool                     `json:"ok"`
	Error          string                   `json:"error,omitempty"`
	DocumentID     uint64                   `json:"documentId,omitempty"`
	SnapshotID     uint64                   `json:"snapshotId,omitempty"`
	Version        uint64                   `json:"version,omitempty"`
	SnapshotPath   string                   `json:"snapshotPath,omitempty"`
	NodeCount      int                      `json:"nodeCount,omitempty"`
	LanguageID     uint32                   `json:"languageId,omitempty"`
	Definition     *gx.DefOut               `json:"definition,omitempty"`
	TargetNodeID   uint64                   `json:"targetNodeId,omitempty"`
	Hover          *hoverOut                `json:"hover,omitempty"`
	References     []gx.RefOut              `json:"references,omitempty"`
	Usages         []uint64                 `json:"usages,omitempty"`
	Edits          []gx.TextEditOut         `json:"edits,omitempty"`
	// 跨文件扩展（P5）：结果带文件 URI，供 IDE 生成多文件 WorkspaceEdit。
	FileDefinition    *gx.FileDefOut       `json:"fileDefinition,omitempty"`
	FileReferences    []gx.FileRefOut      `json:"fileReferences,omitempty"`
	FileEdits         []gx.FileTextEditOut `json:"fileEdits,omitempty"`
	// §10.15：typeDefinition / implementation（跨文件，与 LSP 同源 gxcore）。
	TypeDefinition  *gx.FileDefOut  `json:"typeDefinition,omitempty"`
	Implementations []gx.FileDefOut `json:"implementations,omitempty"`
	// §10.17：completion / signatureHelp（与 LSP 同源 gxcore 编辑器能力）。
	Completions []gx.CompletionOut `json:"completions,omitempty"`
	Signature   *gx.SignatureOut   `json:"signature,omitempty"`
	SemanticTokens []semantic.SemanticToken `json:"semanticTokens,omitempty"`
	Symbols        []symbolOut              `json:"symbols,omitempty"`
	Diagnostics    []struct{}               `json:"diagnostics,omitempty"`
	ElapsedMs      int64                    `json:"elapsedMs,omitempty"`
}

type server struct {
	svc      *gx.Service
	listener net.Listener // SHUTDOWN 时关闭，唤醒 accept 循环
	// documentId -> uri：FIND_USAGES 客户端只带 documentId，反查后定位文档。
	docURI map[uint64]string
	done   chan struct{} // SHUTDOWN 时关闭，accept 循环据此优雅退出
}

func (s *server) shutdown() {
	if s.done != nil {
		select {
		case <-s.done: // 已关闭
		default:
			close(s.done)
		}
	}
	if s.listener != nil {
		_ = s.listener.Close()
	}
}

// versionedOps 需要版本校验的语义操作（对齐 tsgoserver 的 P1-6 整改）。
var versionedOps = map[string]bool{
	"RESOLVE": true, "FIND_USAGES": true, "RENAME": true,
	"HOVER": true, "SEMANTIC_TOKENS": true, "DIAGNOSE": true, "COMPLETE": true,
}

func elapsed(t time.Time) int64 { return time.Since(t).Milliseconds() }

func (s *server) dispatch(c *command) response {
	start := time.Now()

	// 版本校验：expectedVersion>0 且与文档当前版本不符 -> 过期请求直接拒绝。
	if versionedOps[c.Op] && c.ExpectedVersion.u64() > 0 {
		uri := c.URI
		if c.Op == "FIND_USAGES" { // 客户端该 op 只带 documentId
			uri = s.docURI[c.DocumentID.u64()]
		}
		m, err := s.svc.Meta(uri)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		if m.Version != c.ExpectedVersion.u64() {
			return response{OK: false,
				Error: fmt.Sprintf("stale request: expected version %d, document at %d",
					c.ExpectedVersion.u64(), m.Version), ElapsedMs: elapsed(start)}
		}
	}

	switch c.Op {
	case "OPEN_DOCUMENT":
		res, err := s.svc.OpenDocument(c.URI, c.Text, c.Version.u64(), c.SnapshotID.u64(), c.DocumentID.u64(), c.ImportPath)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		s.docURI[c.DocumentID.u64()] = c.URI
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
		r := response{OK: true, Definition: def, ElapsedMs: elapsed(start)}
		if def != nil {
			r.TargetNodeID = def.NodeID // 客户端读 targetNodeId
		}
		return withMeta(r, metaOf(s.svc.Meta(c.URI)))

	case "FIND_USAGES":
		uri := c.URI
		if uri == "" {
			uri = s.docURI[c.DocumentID.u64()]
		}
		ids, err := s.svc.FindUsagesNodeID(uri, c.NodeID.u64())
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, Usages: ids, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(uri)))

	case "RENAME":
		edits, err := s.svc.RenameNodeID(c.URI, c.NodeID.u64(), c.NewName)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, Edits: edits, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "HOVER":
		// 客户端发 offsetUtf16；gxcore.Query 入口是 (line, byteCol)，先转换。
		line, col := utf16ToLineCol(sourceOf(s.svc, c.URI), c.OffsetUtf16)
		h, err := s.svc.Hover(c.URI, line, col)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		r := response{OK: true, ElapsedMs: elapsed(start)}
		if h != nil {
			r.Hover = hoverFrom(h)
		}
		return withMeta(r, metaOf(s.svc.Meta(c.URI)))

	case "HOVER_BY_ID": // 扩展：byId 直查（GX 主路径，客户端暂未用）
		h, err := s.svc.HoverNodeID(c.URI, c.NodeID.u64())
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		r := response{OK: true, ElapsedMs: elapsed(start)}
		if h != nil {
			r.Hover = hoverFrom(h)
		}
		return withMeta(r, metaOf(s.svc.Meta(c.URI)))

	case "SEMANTIC_TOKENS":
		tokens, err := s.svc.SemanticTokens(c.URI)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, SemanticTokens: tokens, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "SYMBOLS":
		// 客户端 symbols() 用 documentId 枚举 nodeId（测试/诊断路径）。
		uri := c.URI
		if uri == "" {
			uri = s.docURI[c.DocumentID.u64()]
		}
		syms, err := s.svc.Symbols(uri)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		out := make([]symbolOut, 0, len(syms))
		for _, sym := range syms {
			out = append(out, symbolOut{NodeID: sym.NodeID, Name: sym.Name, Kind: sym.Kind})
		}
		return withMeta(response{OK: true, Symbols: out, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(uri)))

	case "DIAGNOSE":
		// GX 当前不产出诊断；返回 ok + 空数组，保持 prefetch 链路不报错。
		return withMeta(response{OK: true, Diagnostics: []struct{}{},
			ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "COMPLETE", "COMPLETION_XFILE": // §10.17：补全（gxcore 统一核心）
		cands, err := s.svc.CompletionAt(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, Completions: cands, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "SIGNATURE_XFILE": // §10.17：实参位置签名（gxcore 统一核心）
		sig, err := s.svc.SignatureAt(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, Signature: sig, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "DEFINITION": // 扩展：位置查定义（line/byteCol）
		def, err := s.svc.Definition(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		r := response{OK: true, Definition: def, ElapsedMs: elapsed(start)}
		if def != nil {
			r.TargetNodeID = def.NodeID
		}
		return withMeta(r, metaOf(s.svc.Meta(c.URI)))

	case "REFERENCES": // 扩展：位置查引用（line/byteCol）
		refs, err := s.svc.References(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, References: refs, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "DEFINITION_XFILE": // 扩展：跨文件定义（同包别的文件也能跳转）
		// 客户端两种坐标：offsetUtf16（IDE 语义预取，与 HOVER 对称）或 line/byteCol（位置兜底）。
		// IDE 侧拿到的光标是 UTF-16 偏移，转成字节坐标再交给 gxcore.Query，避免 IDE 侧算字节列出错。
		line, col := c.Line, c.ByteCol
		if c.OffsetUtf16 > 0 {
			line, col = utf16ToLineCol(sourceOf(s.svc, c.URI), c.OffsetUtf16)
		}
		def, err := s.svc.DefinitionCrossFile(c.URI, line, col)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, FileDefinition: def, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "REFERENCES_XFILE": // 扩展：跨文件引用
		refs, err := s.svc.ReferencesCrossFile(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, FileReferences: refs, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "RENAME_XFILE": // 扩展：跨文件重命名
		edits, err := s.svc.RenameCrossFile(c.URI, c.Line, c.ByteCol, c.NewName)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, FileEdits: edits, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "TYPE_DEFINITION_XFILE": // §10.15：符号的类型声明（gxcore 统一核心）
		def, err := s.svc.TypeDefinitionCrossFile(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, TypeDefinition: def, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

	case "IMPLEMENTATIONS_XFILE": // §10.15：接口的全部实现类型（gxcore 轻量类型图）
		defs, err := s.svc.ImplementationsCrossFile(c.URI, c.Line, c.ByteCol)
		if err != nil {
			return response{OK: false, Error: err.Error(), ElapsedMs: elapsed(start)}
		}
		return withMeta(response{OK: true, Implementations: defs, ElapsedMs: elapsed(start)}, metaOf(s.svc.Meta(c.URI)))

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

func hoverFrom(h *gx.HoverOut) *hoverOut {
	o := &hoverOut{
		Contents: h.Doc, StartUtf16: h.StartUtf16, EndUtf16: h.EndUtf16,
		Name: h.Name, TypeText: h.TypeText, Doc: h.Doc, Role: h.Role,
	}
	if o.Contents == "" {
		o.Contents = h.TypeText
	}
	if o.Contents == "" {
		o.Contents = h.Name
	}
	return o
}

// sourceOf 从已打开文档取源码（HOVER 的 offset→line/col 转换需要）。
func sourceOf(svc *gx.Service, uri string) string { return svc.Source(uri) }

// metaOf 把 Meta 的 (值,错误) 压成单值，便于内联到 withMeta。
func metaOf(m *gx.DocMeta, _ error) *gx.DocMeta { return m }

func withMeta(r response, m *gx.DocMeta) response {
	if m != nil {
		r.SnapshotID, r.Version = m.SnapshotID, m.Version
	}
	return r
}

// utf16ToLineCol 把 UTF-16 code-unit offset 转成 0 基 (line, byteCol)。
// byteCol 是 gxcore.Query 的入口约定（按字节列），故先 UTF-16→字节偏移再数行。
func utf16ToLineCol(src string, off int) (int, int) {
	if off <= 0 || src == "" {
		return 0, 0
	}
	// UTF-16 code-unit offset -> byte offset。
	units, byteOff := 0, len(src)
	for i, r := range src {
		if units >= off {
			byteOff = i
			break
		}
		if r > 0xFFFF { // 非 BMP：2 个 code unit（surrogate pair）
			units += 2
		} else {
			units++
		}
	}
	if byteOff > len(src) {
		byteOff = len(src)
	}
	// byte offset -> (line, byteCol)。
	line, col := 0, 0
	for i := 0; i < byteOff; i++ {
		if src[i] == '\n' {
			line++
			col = 0
		} else {
			col++
		}
	}
	return line, col
}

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

	srv := &server{svc: svc, listener: ln, docURI: map[uint64]string{}, done: make(chan struct{})}
	for {
		conn, err := ln.Accept()
		if err != nil {
			select {
			case <-srv.done: // SHUTDOWN 触发的关闭：优雅退出
				return
			default:
				fmt.Fprintln(os.Stderr, "accept:", err)
				continue
			}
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
			srv.shutdown()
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
