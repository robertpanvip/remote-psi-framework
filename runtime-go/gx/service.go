// Package gx service.go —— GX 语言服务进程（docs/24 §2.3 P4）。
//
// 它是 tsgoserver 的 GX 对应物，但不需要外部 LSP：语言语义完全来自 gox-core
// 统一核心（gxcore.Parse/Analyze/Query），framework 只负责编码成 Snapshot +
// 精确语义边，经 byId / RPC 喂给 idea-plugin。
//
// 能力对齐 tsgoserver：OPEN_DOCUMENT / RESOLVE / FIND_USAGES / RENAME /
// HOVER / DEFINITION / REFERENCES / SEMANTIC_TOKENS。
// byId 架构下主路径按 nodeId 查询（UTF-16 区间来自 semantic.Table）；
// 位置查询（line/byteCol）走 gxcore.Query，仅作编辑器光标兜底。
package gx

import (
	"fmt"
	"strings"
	"sync"

	gxcore "github.com/robertpanvip/gox-core/pkg/gxcore"
	"remote-psi/runtime-go/semantic"
	"remote-psi/runtime-go/snapshot"
)

// OpenResult 是 OPEN_DOCUMENT 的返回（与 tsgoserver.OpenResult 同形状）。
type OpenResult struct {
	DocumentID   uint64 `json:"documentId"`
	SnapshotID   uint64 `json:"snapshotId"`
	Version      uint64 `json:"version"`
	SnapshotPath string `json:"snapshotPath"`
	NodeCount    int    `json:"nodeCount"`
	LanguageID   uint32 `json:"languageId"`
}

// DefOut 是一次定义查询的结果（节点 ID + UTF-16 区间）。
type DefOut struct {
	NodeID     uint64 `json:"nodeId,omitempty"`
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
	Name       string `json:"name,omitempty"`
	Role       int    `json:"role,omitempty"`
}

// HoverOut 是悬停结果。
type HoverOut struct {
	Name       string `json:"name"`
	TypeText   string `json:"typeText,omitempty"`
	Doc        string `json:"doc,omitempty"`
	Role       int    `json:"role,omitempty"`
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
}

// RefOut 是一条引用位置。
type RefOut struct {
	NodeID     uint64 `json:"nodeId"`
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
}

// TextEditOut 与 semantic.TextEdit 对齐（UTF-16 区间）。
type TextEditOut struct {
	StartUtf16  uint32 `json:"startUtf16"`
	EndUtf16    uint32 `json:"endUtf16"`
	Replacement string `json:"replacement"`
}

type docState struct {
	uri          string
	text         string
	importPath   string // 文档所属包完整 import 路径（IDE 可选提供，区分同名包）
	version      uint64
	snapshotID   uint64
	documentID   uint64
	snapshotPath string
	query        *gxcore.Query
	table        *semantic.Table
	ast          *gxcore.AST
}

// DocMeta 是一个已打开 GX 文档的 Snapshot 元信息（对齐 tsgo.DocMeta）。
type DocMeta struct {
	DocumentID   uint64 `json:"documentId"`
	SnapshotID   uint64 `json:"snapshotId"`
	Version      uint64 `json:"version"`
	SnapshotPath string `json:"snapshotPath"`
}

// Service 持有每个已打开 .gx 文档的统一核心 + Snapshot + 语义表。
// 并发安全：IDE 的语义请求可能并发到达，文档状态用 RWMutex 保护。
type Service struct {
	mu     sync.RWMutex
	outDir string
	docs   map[string]*docState
}

// NewService 创建 GX 语言服务。outDir 为快照发布目录（与 framework SnapshotReader 约定一致）。
func NewService(outDir string) *Service {
	return &Service{outDir: outDir, docs: map[string]*docState{}}
}

// OpenDocument 解析源码、发布 Snapshot、构建语义表与位置查询门面。
// importPath 可选：提供后 gxcore 用它区分同名包（a/util 与 b/util）。
func (s *Service) OpenDocument(uri, text string, version, snapshotID, documentID uint64, importPath ...string) (*OpenResult, error) {
	if uri == "" || snapshotID == 0 || documentID == 0 {
		return nil, fmt.Errorf("gx: uri/snapshotId/documentId required")
	}
	data, err := BuildSnapshotBytes(text, snapshotID, documentID, version)
	if err != nil {
		return nil, err
	}
	path, err := snapshot.PublishAtomic(s.outDir, snapshotID, data)
	if err != nil {
		return nil, fmt.Errorf("gx: publish snapshot: %w", err)
	}
	table, err := BuildSymbols(text, snapshotID, version)
	if err != nil {
		return nil, err
	}
	ast := gxcore.Parse(text)
	q := gxcore.NewQuery(text)

	ip := ""
	if len(importPath) > 0 {
		ip = importPath[0]
	}
	s.mu.Lock()
	s.docs[uri] = &docState{
		uri: uri, text: text, importPath: ip, version: version, snapshotID: snapshotID,
		documentID: documentID, snapshotPath: path, query: q, table: table, ast: ast,
	}
	s.mu.Unlock()

	return &OpenResult{
		DocumentID: documentID, SnapshotID: snapshotID, Version: version,
		SnapshotPath: path, NodeCount: ast.Size(), LanguageID: LanguageIDGX,
	}, nil
}

func (s *Service) getDoc(uri string) (*docState, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	d, ok := s.docs[uri]
	if !ok {
		return nil, fmt.Errorf("gx: document not open: %s", uri)
	}
	return d, nil
}

// Meta 返回该文档最近一次发布的 Snapshot 元信息（对齐 tsgo.Service.Meta）。
func (s *Service) Meta(uri string) (*DocMeta, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	return &DocMeta{
		DocumentID: d.documentID, SnapshotID: d.snapshotID,
		Version: d.version, SnapshotPath: d.snapshotPath,
	}, nil
}

// Source 返回该文档最近一次 open 的源码文本（供 offsetUtf16→line/col 转换）。
func (s *Service) Source(uri string) string {
	d, err := s.getDoc(uri)
	if err != nil {
		return ""
	}
	return d.text
}

func defOut(nodeID uint64, t *semantic.Table) *DefOut {
	sym, ok := t.SymbolByID(nodeID)
	if !ok {
		return &DefOut{NodeID: nodeID}
	}
	return &DefOut{
		NodeID: nodeID, StartUtf16: sym.StartUtf16, EndUtf16: sym.EndUtf16,
		Name: sym.Name, Role: sym.Role,
	}
}

// ResolveNodeID 把引用节点 ID 精确解析到声明节点 ID（by 精确边，非按名），
// 并返回声明的 UTF-16 区间——IDE 的 Ctrl+Click 主路径。
func (s *Service) ResolveNodeID(uri string, nodeID uint64) (*DefOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	defID := d.table.Resolve(nodeID)
	if defID == 0 {
		return nil, nil
	}
	return defOut(defID, d.table), nil
}

// FindUsagesNodeID 返回绑定到该声明的全部引用节点 ID（精确边反查）。
func (s *Service) FindUsagesNodeID(uri string, nodeID uint64) ([]uint64, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	return d.table.FindUsages(nodeID), nil
}

// RenameNodeID 为绑定到该声明的所有引用（含声明）生成 UTF-16 TextEdit。
func (s *Service) RenameNodeID(uri string, nodeID uint64, newName string) ([]TextEditOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	edits, err := d.table.Rename(nodeID, newName)
	if err != nil {
		return nil, err
	}
	out := make([]TextEditOut, 0, len(edits))
	for _, e := range edits {
		out = append(out, TextEditOut{StartUtf16: e.StartUtf16, EndUtf16: e.EndUtf16, Replacement: e.Replacement})
	}
	return out, nil
}

// HoverNodeID 按节点 ID 返回符号说明（类型文本来自 gxcore 语义层）。
func (s *Service) HoverNodeID(uri string, nodeID uint64) (*HoverOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	// 引用 → 声明，取声明侧类型文本更完整。
	id := nodeID
	if defID := d.table.Resolve(nodeID); defID != 0 {
		id = defID
	}
	gid := gxcore.NodeID(id)
	h := d.query.HoverByID(gid)
	// std/外部符号（如 fmt.Sprintf）在 gxcore 精确语义图里没有 RefToDef 边，
	// HoverByID 只给兜底文本或 nil。此时回退 gxcore 类型层（GX→Go+sourcemap+
	// go/types GOROOT）取真实签名；用户包内符号 StdHover 返回 nil，零行为回归。
	// 只在本地 hover 落空时才付出类型层查询成本。
	var std *gxcore.StdHoverResult
	if h == nil || h.TypeText == "" {
		std = s.stdHoverFallback(d, id)
	}
	if std != nil {
		sym, _ := d.table.SymbolByID(id)
		out := &HoverOut{Name: std.Name, TypeText: std.Signature, Doc: std.Markdown, Role: int(gxcore.RoleFunction)}
		if sym.Name != "" {
			out.StartUtf16, out.EndUtf16 = sym.StartUtf16, sym.EndUtf16
		} else if n := d.ast.NodeByID(gid); n != nil {
			out.StartUtf16, out.EndUtf16 = uint32(n.StartUTF16), uint32(n.EndUTF16)
		}
		return out, nil
	}
	if h == nil {
		sym, ok := d.table.SymbolByID(id)
		if !ok {
			return nil, nil
		}
		return &HoverOut{Name: sym.Name, Doc: "symbol " + sym.Name, Role: sym.Role,
			StartUtf16: sym.StartUtf16, EndUtf16: sym.EndUtf16}, nil
	}
	sym, _ := d.table.SymbolByID(id)
	out := &HoverOut{Name: h.Name, TypeText: h.TypeText, Doc: h.Doc, Role: int(h.Role)}
	if sym.Name != "" {
		out.StartUtf16, out.EndUtf16 = sym.StartUtf16, sym.EndUtf16
	}
	return out, nil
}

// stdHoverFallback 对未解析的 std/外部符号回退到 gxcore 类型层 hover。
// id 是引用节点（如 fmt.Sprintf 的 Sprintf）；取其 AST 字节偏移交给 gxcore.StdHover。
// 非 std 符号返回 nil。
func (s *Service) stdHoverFallback(d *docState, id uint64) *gxcore.StdHoverResult {
	n := d.ast.NodeByID(gxcore.NodeID(id))
	if n == nil || n.Name == "" {
		return nil
	}
	return gxcore.StdHover(d.text, n.Start)
}

// Definition 按 0 基 (line, byteCol) 返回声明位置（编辑器光标兜底路径）。
func (s *Service) Definition(uri string, line, byteCol int) (*DefOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	def := d.query.Definition(line, byteCol)
	if def == nil {
		return nil, nil
	}
	return defOut(uint64(def.DefID), d.table), nil
}

// Hover 按位置返回符号说明（编辑器光标兜底路径，IDE HOVER 协议实际使用）。
func (s *Service) Hover(uri string, line, byteCol int) (*HoverOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	id := d.query.ResolveIDAt(line, byteCol)
	if id == nil {
		// 未解析引用（std/外部符号无语义边）→ 直接走类型层 fallback。
		off := lineByteColOffset(d.text, line, byteCol)
		if off < 0 {
			return nil, nil
		}
		n := d.query.NamedNodeAtOffset(off)
		if n == nil || n.Name == "" {
			return nil, nil
		}
		std := gxcore.StdHover(d.text, n.Start)
		if std == nil {
			return nil, nil
		}
		return &HoverOut{Name: std.Name, TypeText: std.Signature, Doc: std.Markdown,
			Role: int(gxcore.RoleFunction),
			StartUtf16: uint32(n.StartUTF16), EndUtf16: uint32(n.EndUTF16)}, nil
	}
	return s.HoverNodeID(uri, uint64(*id))
}

// References 按位置返回全部引用（精确边），节点 ID + UTF-16 区间。
func (s *Service) References(uri string, line, byteCol int) ([]RefOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	id := d.query.ResolveIDAt(line, byteCol)
	if id == nil {
		return nil, nil
	}
	defID := uint64(*id)
	// 若命中的是引用，先解析到声明。
	if r := d.table.Resolve(defID); r != 0 {
		defID = r
	}
	refs := d.table.FindUsages(defID)
	out := make([]RefOut, 0, len(refs))
	for _, rid := range refs {
		sym, ok := d.table.SymbolByID(rid)
		if !ok {
			continue
		}
		out = append(out, RefOut{NodeID: rid, StartUtf16: sym.StartUtf16, EndUtf16: sym.EndUtf16})
	}
	return out, nil
}

// SemanticTokens 返回全部符号的语义高亮区间。
func (s *Service) SemanticTokens(uri string) ([]semantic.SemanticToken, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	return d.table.SemanticTokens(), nil
}

// Symbols 返回全部符号（供 TcpSemanticRpcClient.symbols() 枚举 nodeId 定位引用/声明）。
func (s *Service) Symbols(uri string) ([]semantic.Symbol, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	return d.table.Symbols(), nil
}

// ---- 跨文件语义（docs/24 §10.9，P5）：核心在 gox-core 的 gxcore.Workspace，
// PSI 与 LSP 共用同一套拼接 + 精确边逻辑；本层只把结果编码成 UTF-16 Snapshot 区间。

// FileDefOut 是跨文件定义结果（带目标文件 URI）。
type FileDefOut struct {
	URI        string `json:"uri"`
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
	Name       string `json:"name,omitempty"`
	Role       int    `json:"role,omitempty"`
	// Line/Col 是目标文件内的 0 基行列，仅供外部文件（std/GOROOT）跳转使用；
	// 当前文档内跳转仍走 StartUtf16/EndUtf16。默认 0 表示未设置。
	Line int `json:"line,omitempty"`
	Col  int `json:"col,omitempty"`
}

// FileRefOut 是跨文件引用位置（带文件 URI）。
type FileRefOut struct {
	URI        string `json:"uri"`
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
}

// FileTextEditOut 是跨文件重命名编辑（带文件 URI）。
type FileTextEditOut struct {
	URI         string `json:"uri"`
	StartUtf16  uint32 `json:"startUtf16"`
	EndUtf16    uint32 `json:"endUtf16"`
	Replacement string `json:"replacement"`
}

// CompletionOut 是一条编辑器补全候选（与 LSP CompletionItem 语义同源）。
type CompletionOut struct {
	Name   string `json:"name"`
	Kind   int    `json:"kind"` // gxcore SymbolRole: 1 func 3 var 4 type 5 enum
	Detail string `json:"detail,omitempty"`
}

// SignatureParamOut 是签名中一个参数在 label 内的字节区间。
type SignatureParamOut struct {
	Start int `json:"start"`
	End   int `json:"end"`
}

// SignatureOut 是被调函数的签名提示（与 LSP SignatureHelp 语义同源）。
type SignatureOut struct {
	Label       string              `json:"label"`
	Params      []SignatureParamOut `json:"params,omitempty"`
	ActiveParam int                 `json:"activeParam"`
}

// workspace 在已打开文档上构建跨文件查询视图。PSI 请求频率低，不缓存，
// 读锁下取快照后立即释放——避免与 OpenDocument 写入竞争。
func (s *Service) workspace() *gxcore.Workspace {
	s.mu.RLock()
	docs := make([]gxcore.WSDoc, 0, len(s.docs))
	for uri, d := range s.docs {
		docs = append(docs, gxcore.WSDoc{URI: uri, Src: d.text, ImportPath: d.importPath})
	}
	s.mu.RUnlock()
	return gxcore.NewWorkspace(docs)
}

// DefinitionCrossFile 按 (uri, line, byteCol) 跨文件查定义（含同包别的文件）。
// 工作区内符号走 gxcore.Workspace 精确语义；工作区外（std/GOROOT）符号回退
// gxcore 类型层，返回带 file:// URI + 行列的真实声明位置。
func (s *Service) DefinitionCrossFile(uri string, line, byteCol int) (*FileDefOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	def := s.workspace().Definition(uri, line, byteCol)
	if def == nil {
		return s.stdDefinitionFallback(d, line, byteCol)
	}
	return &FileDefOut{URI: def.Loc.URI, StartUtf16: uint32(def.Loc.UTF16),
		EndUtf16: uint32(def.End.UTF16), Name: def.Name, Role: int(def.Role)}, nil
}

// stdDefinitionFallback 对 (line, byteCol) 处 std/外部符号回退到 gxcore 类型层定义。
// 把 0 基 (line, byteCol) 换成 GX 字节偏移，取该位置的 AST 锚点名，交给
// gxcore.StdDefinition；返回 file:// URI + 0 基行列。非 std 符号返回 (nil, nil)。
func (s *Service) stdDefinitionFallback(d *docState, line, byteCol int) (*FileDefOut, error) {
	off := lineByteColOffset(d.text, line, byteCol)
	if off < 0 {
		return nil, nil
	}
	n := d.query.NamedNodeAtOffset(off)
	if n == nil || n.Name == "" {
		return nil, nil
	}
	sd := gxcore.StdDefinition(d.text, n.Start)
	if sd == nil {
		return nil, nil
	}
	return &FileDefOut{
		URI: "file://" + sd.File, Name: sd.Name,
		Line: sd.Line - 1, Col: sd.Col - 1, // gxcore 返回 1 基，外部文件跳转用 0 基
	}, nil
}

// lineByteColOffset 把 0 基 (line, byteCol) 转成源码字节偏移；越界返回 -1。
func lineByteColOffset(src string, line, byteCol int) int {
	if line < 0 || byteCol < 0 {
		return -1
	}
	off := 0
	for i := 0; i < line; i++ {
		nl := strings.IndexByte(src[off:], '\n')
		if nl < 0 {
			return -1
		}
		off += nl + 1
	}
	if off+byteCol > len(src) {
		return -1
	}
	return off + byteCol
}

// TypeDefinitionCrossFile 按 (uri, line, byteCol) 查符号的「类型」声明（§10.15）。
// 用户包内类型（本地/跨包/点导入/函数返回值推断）走 gxcore；std/universe 无本地
// 声明时返回 nil。与 LSP textDocument/typeDefinition 同源。
func (s *Service) TypeDefinitionCrossFile(uri string, line, byteCol int) (*FileDefOut, error) {
	if _, err := s.getDoc(uri); err != nil {
		return nil, err
	}
	def := s.workspace().TypeDefinition(uri, line, byteCol)
	if def == nil {
		return nil, nil
	}
	return &FileDefOut{URI: def.Loc.URI, StartUtf16: uint32(def.Loc.UTF16),
		EndUtf16: uint32(def.End.UTF16), Name: def.Name, Role: int(def.Role)}, nil
}

// ImplementationsCrossFile 按 (uri, line, byteCol) 查接口的全部实现类型（§10.15）。
// 与 LSP textDocument/implementation 同源；非接口返回空切片。
func (s *Service) ImplementationsCrossFile(uri string, line, byteCol int) ([]FileDefOut, error) {
	if _, err := s.getDoc(uri); err != nil {
		return nil, err
	}
	defs := s.workspace().Implementations(uri, line, byteCol)
	out := make([]FileDefOut, 0, len(defs))
	for _, d := range defs {
		out = append(out, FileDefOut{URI: d.Loc.URI, StartUtf16: uint32(d.Loc.UTF16),
			EndUtf16: uint32(d.End.UTF16), Name: d.Name, Role: int(d.Role)})
	}
	return out, nil
}

// ReferencesCrossFile 按 (uri, line, byteCol) 跨文件查全部引用（含同包别的文件）。
func (s *Service) ReferencesCrossFile(uri string, line, byteCol int) ([]FileRefOut, error) {
	if _, err := s.getDoc(uri); err != nil {
		return nil, err
	}
	refs := s.workspace().References(uri, line, byteCol)
	out := make([]FileRefOut, 0, len(refs))
	for _, r := range refs {
		out = append(out, FileRefOut{URI: r.Start.URI, StartUtf16: uint32(r.Start.UTF16), EndUtf16: uint32(r.End.UTF16)})
	}
	return out, nil
}

// RenameCrossFile 按 (uri, line, byteCol) 跨文件重命名：声明 + 同包引用全纳入。
func (s *Service) RenameCrossFile(uri string, line, byteCol int, newName string) ([]FileTextEditOut, error) {
	if _, err := s.getDoc(uri); err != nil {
		return nil, err
	}
	rt := s.workspace().RenameTargetAt(uri, line, byteCol)
	if rt == nil {
		return nil, nil
	}
	out := make([]FileTextEditOut, 0, 1+len(rt.RefRanges))
	add := func(r gxcore.FileRange) {
		if r.Start.URI == "" {
			return
		}
		out = append(out, FileTextEditOut{URI: r.Start.URI, StartUtf16: uint32(r.Start.UTF16),
			EndUtf16: uint32(r.End.UTF16), Replacement: newName})
	}
	add(rt.DeclRange)
	for _, r := range rt.RefRanges {
		add(r)
	}
	return out, nil
}

// CompletionAt 按 (uri, line, byteCol) 在点号上下文给出成员补全（§10.17）。
// 用户包内类型方法/struct 字段/跨包 pub 成员走 gxcore 精确语义；
// std/未知 receiver 返回空切片，交回 IDE 侧符号表补全。
func (s *Service) CompletionAt(uri string, line, byteCol int) ([]CompletionOut, error) {
	if _, err := s.getDoc(uri); err != nil {
		return nil, err
	}
	cands := s.workspace().Completion(uri, line, byteCol)
	out := make([]CompletionOut, 0, len(cands))
	for _, c := range cands {
		out = append(out, CompletionOut{Name: c.Name, Kind: int(c.Kind), Detail: c.Detail})
	}
	return out, nil
}

// SignatureAt 按 (uri, line, byteCol) 在实参位置给出被调函数签名（§10.17）。
// 用户包内函数/方法走 gxcore Bindings 精确签名；std/未知返回 nil。
// 本方法不含 GOROOT 回退——PSI 以 GX 用户代码为权威，std 由 IDE 侧类型系统补齐。
func (s *Service) SignatureAt(uri string, line, byteCol int) (*SignatureOut, error) {
	if _, err := s.getDoc(uri); err != nil {
		return nil, err
	}
	info := s.workspace().SignatureAt(uri, line, byteCol)
	if info == nil {
		return nil, nil
	}
	params := make([]SignatureParamOut, 0, len(info.Params))
	from := strings.Index(info.Label, "(")
	if from < 0 {
		from = 0
	}
	for _, pt := range info.Params {
		if pt == "" {
			params = append(params, SignatureParamOut{})
			continue
		}
		idx := strings.Index(info.Label[from:], pt)
		if idx < 0 {
			params = append(params, SignatureParamOut{})
			continue
		}
		st := from + idx
		params = append(params, SignatureParamOut{Start: st, End: st + len(pt)})
		from = st + len(pt)
	}
	return &SignatureOut{Label: info.Label, Params: params, ActiveParam: info.ActiveParam}, nil
}
