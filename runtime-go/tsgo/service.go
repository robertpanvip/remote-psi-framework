package tsgo

import (
	"encoding/json"
	"fmt"
	"strings"
	"sync"
	"time"

	"remote-psi/runtime-go/snapshot"
)

// Service 是对外暴露的 TypeScript 桥接服务。
// 它内部持有 tsc/tsgo LSP 子进程，对外只提供 Snapshot + 语义 RPC 所需的数据。
type Service struct {
	mu          sync.RWMutex
	lsp         *LspClient
	outDir      string
	rootURI     string
	docs        map[string]*docState
	tokenLegend []string // semanticTokensProvider.legend.tokenTypes（initialize 时缓存）
}

// DocMeta 是一个已打开文档的 Snapshot 元信息。
type DocMeta struct {
	DocumentID   uint64 `json:"documentId"`
	SnapshotID   uint64 `json:"snapshotId"`
	Version      uint64 `json:"version"`
	SnapshotPath string `json:"snapshotPath"`
}

type docState struct {
	uri        string
	text       string
	version    uint64
	snapshotID uint64
	documentID uint64
	parsed     *tsParseResult
}

// OpenResult 是 OPEN_DOCUMENT 的返回。
type OpenResult struct {
	DocumentID  uint64 `json:"documentId"`
	SnapshotID  uint64 `json:"snapshotId"`
	Version     uint64 `json:"version"`
	SnapshotPath string `json:"snapshotPath"`
	NodeCount   int    `json:"nodeCount"`
	LanguageID  uint32 `json:"languageId"`
}

// DiagnosticOut 是 DIAGNOSE 的单条输出（UTF-16 offset）。
type DiagnosticOut struct {
	StartUtf16 int     `json:"startUtf16"`
	EndUtf16   int     `json:"endUtf16"`
	Severity   int     `json:"severity"`
	Message    string  `json:"message"`
	Code       string  `json:"code,omitempty"`
	Source     string  `json:"source,omitempty"`
}

// DefinitionOut 是 DEFINITION 的目标（UTF-16 offset + nodeId）。
type DefinitionOut struct {
	URI        string `json:"uri"`
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
	NodeID     uint64 `json:"nodeId,omitempty"`
}

// HoverOut 是 HOVER 的 quickInfo 结果（UTF-16 区间 + 渲染后的纯文本）。
// 与 inproc/engine.go 的 HoverOut 字段语义一致，供 IDE DocumentationProvider 消费。
type HoverOut struct {
	Contents   string `json:"contents"`
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
}

// ReferenceOut 是 REFERENCES 的单条结果。
type ReferenceOut struct {
	URI        string `json:"uri"`
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
	NodeID     uint64 `json:"nodeId,omitempty"`
}

// TextEditOut 是 RENAME 的单条编辑。
type TextEditOut struct {
	StartUtf16  int    `json:"startUtf16"`
	EndUtf16    int    `json:"endUtf16"`
	Replacement string `json:"replacement"`
}

// CompletionOut 是 COMPLETE 的候选。
type CompletionOut struct {
	Label    string `json:"label"`
	Kind     int    `json:"kind,omitempty"`
	Detail   string `json:"detail,omitempty"`
	SortText string `json:"sortText,omitempty"`
}

// LSP 输入结构。
type lspTextDocument struct {
	URI string `json:"uri"`
}

type lspDidOpenParams struct {
	TextDocument struct {
		URI        string `json:"uri"`
		LanguageID string `json:"languageId"`
		Version    int    `json:"version"`
		Text       string `json:"text"`
	} `json:"textDocument"`
}

type lspDidChangeParams struct {
	TextDocument struct {
		URI     string `json:"uri"`
		Version int    `json:"version"`
	} `json:"textDocument"`
	ContentChanges []struct {
		Text string `json:"text"`
	} `json:"contentChanges"`
}

type lspPosition struct {
	Line      int `json:"line"`
	Character int `json:"character"`
}

type lspRange struct {
	Start lspPosition `json:"start"`
	End   lspPosition `json:"end"`
}

type lspLocation struct {
	URI   string   `json:"uri"`
	Range lspRange `json:"range"`
}

type lspDiagnostic struct {
	Range    lspRange      `json:"range"`
	Severity int           `json:"severity"`
	Code     json.Number   `json:"code"`
	Message  string        `json:"message"`
	Source   string        `json:"source"`
}

type lspDiagnosticResult struct {
	Kind  string          `json:"kind"`
	Items []lspDiagnostic `json:"items"`
}

type lspCompletionItem struct {
	Label    string `json:"label"`
	Kind     int    `json:"kind"`
	Detail   string `json:"detail"`
	SortText string `json:"sortText"`
}

type lspCompletionList struct {
	Items []lspCompletionItem `json:"items"`
}

type lspTextEdit struct {
	Range lspRange `json:"range"`
	NewText string `json:"newText"`
}

type lspWorkspaceEdit struct {
	Changes map[string][]lspTextEdit `json:"changes"`
}

// lspHover 是 textDocument/hover 的响应。contents 是联合类型，保留原始 JSON
// 由 hoverTextFromLsp 按 MarkupContent / string / MarkedString[] 顺序提取。
type lspHover struct {
	Contents json.RawMessage `json:"contents"`
	Range    *lspRange       `json:"range"`
}

// NewService 启动 tsc/tsgo LSP 子进程。rootURI 为空时使用默认探测目录。
func NewService(tscBinary string, outDir string, rootURI string) (*Service, error) {
	if rootURI == "" {
		rootURI = "file:///tmp/tsgo-e2e"
	}
	lsp, err := NewLspClient(tscBinary)
	if err != nil {
		return nil, err
	}
	s := &Service{lsp: lsp, outDir: outDir, rootURI: rootURI, docs: map[string]*docState{}}
	if err := s.initialize(); err != nil {
		_ = lsp.Close()
		return nil, err
	}
	return s, nil
}

func (s *Service) initialize() error {
	root := s.rootURI
	params := map[string]any{
		"processId": nil,
		"rootUri":   root,
		"capabilities": map[string]any{
			"textDocument": map[string]any{
				"publishDiagnostics": map[string]any{"relatedInformation": true},
			},
		},
		"workspaceFolders": []map[string]any{{"uri": root, "name": "tsgo-e2e"}},
	}
	initResult, err := s.lsp.Call("initialize", params, 30*time.Second)
	if err != nil {
		return fmt.Errorf("lsp initialize: %w", err)
	}
	// 缓存 semanticTokens legend（不支持时留空，SemanticTokens 优雅降级返回空）。
	s.tokenLegend = parseSemanticTokenLegend(initResult)
	if err := s.lsp.Notify("initialized", map[string]any{}); err != nil {
		return fmt.Errorf("lsp initialized: %w", err)
	}
	return nil
}

// OpenDocument 打开/覆盖一个 TypeScript 文档并发布 Snapshot。
func (s *Service) OpenDocument(uri string, text string, version uint64,
	snapshotID uint64, documentID uint64) (*OpenResult, error) {
	if uri == "" {
		return nil, fmt.Errorf("uri is required")
	}
	if text == "" {
		return nil, fmt.Errorf("text is required")
	}
	if snapshotID == 0 {
		return nil, fmt.Errorf("snapshotId is required")
	}
	if documentID == 0 {
		return nil, fmt.Errorf("documentId is required")
	}

	parsed := ParseTokens(text)
	nodes := tsToLogical(parsed.Nodes)
	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID:      documentID,
		DocumentID:     documentID,
		TreeID:         documentID,
		SnapshotID:     snapshotID,
		DocumentVersion: version,
		SourceText:     text,
		Nodes:          toSnapshotNodes(nodes),
		LanguageID:     LanguageIDTSGo,
		ParserVersion:  ParserVersionTSGo,
	})
	if err != nil {
		return nil, fmt.Errorf("build snapshot: %w", err)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		return nil, fmt.Errorf("sanity check: %w", err)
	}
	path, err := snapshot.PublishAtomic(s.outDir, snapshotID, data)
	if err != nil {
		return nil, fmt.Errorf("publish snapshot: %w", err)
	}

	var openParams lspDidOpenParams
	openParams.TextDocument.URI = uri
	openParams.TextDocument.LanguageID = "typescript"
	openParams.TextDocument.Version = int(version)
	openParams.TextDocument.Text = text
	if err := s.lsp.Notify("textDocument/didOpen", openParams); err != nil {
		return nil, fmt.Errorf("didOpen: %w", err)
	}

	s.mu.Lock()
	s.docs[uri] = &docState{
		uri:        uri,
		text:       text,
		version:    version,
		snapshotID: snapshotID,
		documentID: documentID,
		parsed:     parsed,
	}
	s.mu.Unlock()

	return &OpenResult{
		DocumentID:   documentID,
		SnapshotID:   snapshotID,
		Version:      version,
		SnapshotPath: path,
		NodeCount:    len(parsed.Nodes),
		LanguageID:   LanguageIDTSGo,
	}, nil
}

func toSnapshotNodes(in []LogicalNodeForSnapshot) []snapshot.LogicalNode {
	out := make([]snapshot.LogicalNode, 0, len(in))
	for _, n := range in {
		out = append(out, snapshot.LogicalNode{
			NodeID:   n.NodeID,
			TypeID:   n.TypeID,
			Flags:    n.Flags,
			ParentID: n.ParentID,
			Name:     n.Name,
			StartByte: n.StartByte,
			EndByte:   n.EndByte,
		})
	}
	return out
}

func (s *Service) getDoc(uri string) (*docState, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	d, ok := s.docs[uri]
	if !ok {
		return nil, fmt.Errorf("document not open: %s", uri)
	}
	return d, nil
}

// Diagnose 拉取 tsgo 诊断并转换为 UTF-16 offset。
func (s *Service) Diagnose(uri string) ([]DiagnosticOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	raw, err := s.lsp.Call("textDocument/diagnostic", map[string]any{
		"textDocument": map[string]any{"uri": uri},
	}, 30*time.Second)
	if err != nil {
		return nil, err
	}
	var res lspDiagnosticResult
	if err := json.Unmarshal(raw, &res); err != nil {
		return nil, fmt.Errorf("decode diagnostics: %w", err)
	}
	out := make([]DiagnosticOut, 0, len(res.Items))
	for _, item := range res.Items {
		start, end := LspRangeToOffsets(d.text, LspRange{
			Start: LspPosition{Line: item.Range.Start.Line, Character: item.Range.Start.Character},
			End:   LspPosition{Line: item.Range.End.Line, Character: item.Range.End.Character},
		})
		out = append(out, DiagnosticOut{
			StartUtf16: start,
			EndUtf16:   end,
			Severity:   item.Severity,
			Message:    item.Message,
			Code:       item.Code.String(),
			Source:     item.Source,
		})
	}
	return out, nil
}

// Definition 返回 tsgo 的声明跳转目标，并把目标 offset 映射回本地节点 ID。
func (s *Service) Definition(uri string, offsetUtf16 int) (*DefinitionOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	raw, err := s.lsp.Call("textDocument/definition", map[string]any{
		"textDocument": map[string]any{"uri": uri},
		"position":     LspPositionForOffset(d.text, offsetUtf16),
	}, 30*time.Second)
	if err != nil {
		return nil, err
	}
	locations, err := decodeLocations(raw)
	if err != nil {
		return nil, err
	}
	if len(locations) == 0 {
		return nil, nil
	}
	loc := locations[0]
	start, end := LspRangeToOffsets(d.text, loc.Range)
	return &DefinitionOut{
		URI:        loc.URI,
		StartUtf16: start,
		EndUtf16:   end,
		NodeID:     d.parsed.NodeIDAtOffset(start),
	}, nil
}

func decodeLocations(raw json.RawMessage) ([]LspLocation, error) {
	if raw == nil || string(raw) == "null" {
		return []LspLocation{}, nil
	}
	var single LspLocation
	if err := json.Unmarshal(raw, &single); err == nil && single.URI != "" {
		return []LspLocation{single}, nil
	}
	var arr []LspLocation
	if err := json.Unmarshal(raw, &arr); err != nil {
		return nil, fmt.Errorf("decode definition locations: %w", err)
	}
	return arr, nil
}

// References 返回 tsgo 的引用列表，并把每条结果映射回本地节点 ID。
func (s *Service) References(uri string, offsetUtf16 int, includeDeclaration bool) ([]ReferenceOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	raw, err := s.lsp.Call("textDocument/references", map[string]any{
		"textDocument": map[string]any{"uri": uri},
		"position":     LspPositionForOffset(d.text, offsetUtf16),
		"context":      map[string]any{"includeDeclaration": includeDeclaration},
	}, 30*time.Second)
	if err != nil {
		return nil, err
	}
	locations, err := decodeLocations(raw)
	if err != nil {
		return nil, err
	}
	out := make([]ReferenceOut, 0, len(locations))
	for _, loc := range locations {
		start, end := LspRangeToOffsets(d.text, loc.Range)
		out = append(out, ReferenceOut{
			URI:        loc.URI,
			StartUtf16: start,
			EndUtf16:   end,
			NodeID:     d.parsed.NodeIDAtOffset(start),
		})
	}
	return out, nil
}

// Rename 调用 tsgo 重命名并把结果转成 UTF-16 TextEdit。
func (s *Service) Rename(uri string, offsetUtf16 int, newName string) ([]TextEditOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	raw, err := s.lsp.Call("textDocument/rename", map[string]any{
		"textDocument": map[string]any{"uri": uri},
		"position":     LspPositionForOffset(d.text, offsetUtf16),
		"newName":      newName,
	}, 30*time.Second)
	if err != nil {
		return nil, err
	}
	var edit lspWorkspaceEdit
	if err := json.Unmarshal(raw, &edit); err != nil {
		return nil, fmt.Errorf("decode rename: %w", err)
	}
	edits, ok := edit.Changes[uri]
	if !ok {
		return []TextEditOut{}, nil
	}
	out := make([]TextEditOut, 0, len(edits))
	for _, e := range edits {
		start, end := LspRangeToOffsets(d.text, LspRange{
			Start: LspPosition{Line: e.Range.Start.Line, Character: e.Range.Start.Character},
			End:   LspPosition{Line: e.Range.End.Line, Character: e.Range.End.Character},
		})
		out = append(out, TextEditOut{
			StartUtf16:  start,
			EndUtf16:    end,
			Replacement: e.NewText,
		})
	}
	return out, nil
}

// Complete 返回 tsgo 的补全候选。
func (s *Service) Complete(uri string, offsetUtf16 int) ([]CompletionOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	raw, err := s.lsp.Call("textDocument/completion", map[string]any{
		"textDocument": map[string]any{"uri": uri},
		"position":     LspPositionForOffset(d.text, offsetUtf16),
	}, 30*time.Second)
	if err != nil {
		return nil, err
	}
	if raw == nil || string(raw) == "null" {
		return []CompletionOut{}, nil
	}
	var list lspCompletionList
	if err := json.Unmarshal(raw, &list); err == nil && list.Items != nil {
		return toCompletionOut(list.Items), nil
	}
	var items []lspCompletionItem
	if err := json.Unmarshal(raw, &items); err != nil {
		return nil, fmt.Errorf("decode completion: %w", err)
	}
	return toCompletionOut(items), nil
}

func toCompletionOut(in []lspCompletionItem) []CompletionOut {
	out := make([]CompletionOut, 0, len(in))
	for _, i := range in {
		out = append(out, CompletionOut{
			Label:    i.Label,
			Kind:     i.Kind,
			Detail:   i.Detail,
			SortText: i.SortText,
		})
	}
	return out
}

// Hover 返回光标处符号的 quickInfo（纯文本）与 UTF-16 区间。
// 调用 LSP textDocument/hover，contents 的联合类型由 hoverTextFromLsp 提取，
// 与 inproc 引擎 Hover 的语义对齐。无 hover（resp=null）时返回 (nil, nil)。
func (s *Service) Hover(uri string, offsetUtf16 int) (*HoverOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	raw, err := s.lsp.Call("textDocument/hover", map[string]any{
		"textDocument": map[string]any{"uri": uri},
		"position":     LspPositionForOffset(d.text, offsetUtf16),
	}, 30*time.Second)
	if err != nil {
		return nil, err
	}
	if raw == nil || string(raw) == "null" {
		return nil, nil
	}
	var h lspHover
	if err := json.Unmarshal(raw, &h); err != nil {
		return nil, fmt.Errorf("decode hover: %w", err)
	}
	start, end := 0, 0
	if h.Range != nil {
		start, end = LspRangeToOffsets(d.text, LspRange{
			Start: LspPosition{Line: h.Range.Start.Line, Character: h.Range.Start.Character},
			End:   LspPosition{Line: h.Range.End.Line, Character: h.Range.End.Character},
		})
	}
	return &HoverOut{
		Contents:   hoverTextFromLsp(h.Contents),
		StartUtf16: start,
		EndUtf16:   end,
	}, nil
}

// hoverTextFromLsp 从 LSP hover.contents 的联合类型里提取纯文本。
// 顺序与 inproc/helpers.go 的 hoverText 一致：MarkupContent.value → string →
// MarkedString.value → MarkedString[].value（取第一个非空）。
func hoverTextFromLsp(raw json.RawMessage) string {
	if len(raw) == 0 || string(raw) == "null" {
		return ""
	}
	// MarkupContent: {"kind":"markdown","value":"..."}
	var markup struct {
		Kind  string `json:"kind"`
		Value string `json:"value"`
	}
	if err := json.Unmarshal(raw, &markup); err == nil && markup.Value != "" {
		return markup.Value
	}
	// 纯字符串
	var str string
	if err := json.Unmarshal(raw, &str); err == nil && str != "" {
		return str
	}
	// MarkedString: {"language":"ts","value":"..."} 或 MarkedString[]
	var single struct {
		Language string `json:"language"`
		Value    string `json:"value"`
	}
	if err := json.Unmarshal(raw, &single); err == nil && single.Value != "" {
		return single.Value
	}
	var many []struct {
		Language string `json:"language"`
		Value    string `json:"value"`
	}
	if err := json.Unmarshal(raw, &many); err == nil {
		for _, m := range many {
			if m.Value != "" {
				return m.Value
			}
		}
	}
	return ""
}

// ResolveNodeID 用 tsgo 解析一个节点 ID，返回目标节点 ID。
func (s *Service) ResolveNodeID(uri string, nodeID uint64) (uint64, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return 0, err
	}
	n := d.parsed.NodeByID(nodeID)
	if n == nil {
		return 0, fmt.Errorf("node not found: %d", nodeID)
	}
	offset := d.parsed.utf16OffsetForByte(int(n.StartByte))
	def, err := s.Definition(uri, offset)
	if err != nil {
		return 0, err
	}
	if def == nil || def.NodeID == 0 {
		return 0, nil
	}
	return def.NodeID, nil
}

// FindUsagesNodeID 用 tsgo 找引用，返回节点 ID 列表。
func (s *Service) FindUsagesNodeID(uri string, nodeID uint64, includeDeclaration bool) ([]uint64, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	n := d.parsed.NodeByID(nodeID)
	if n == nil {
		return nil, fmt.Errorf("node not found: %d", nodeID)
	}
	offset := d.parsed.utf16OffsetForByte(int(n.StartByte))
	refs, err := s.References(uri, offset, includeDeclaration)
	if err != nil {
		return nil, err
	}
	out := make([]uint64, 0, len(refs))
	for _, r := range refs {
		if r.NodeID != 0 {
			out = append(out, r.NodeID)
		}
	}
	return out, nil
}

// RenameNodeID 用 tsgo 重命名一个节点 ID，返回 UTF-16 TextEdit。
func (s *Service) RenameNodeID(uri string, nodeID uint64, newName string) ([]TextEditOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	n := d.parsed.NodeByID(nodeID)
	if n == nil {
		return nil, fmt.Errorf("node not found: %d", nodeID)
	}
	offset := d.parsed.utf16OffsetForByte(int(n.StartByte))
	return s.Rename(uri, offset, newName)
}

// Close 关闭 LSP 子进程。
func (s *Service) Close() error {
	return s.lsp.Close()
}

// Meta 返回文档当前 Snapshot 元信息。
func (s *Service) Meta(uri string) (*DocMeta, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	return &DocMeta{
		DocumentID:   d.documentID,
		SnapshotID:   d.snapshotID,
		Version:      d.version,
		SnapshotPath: snapshotPath(s.outDir, d.snapshotID),
	}, nil
}

// SnapshotPathForUri 返回该文档最近一次发布的 Snapshot 文件路径。
func (s *Service) SnapshotPathForUri(uri string) (string, error) {
	m, err := s.Meta(uri)
	if err != nil {
		return "", err
	}
	return m.SnapshotPath, nil
}

func snapshotPath(outDir string, snapshotID uint64) string {
	return fmt.Sprintf("%s/snapshot-%d.bin", strings.TrimRight(outDir, "/"), snapshotID)
}

// SemanticTokenOut 是语义高亮 token（UTF-16 区间 + 语义角色）。
// role 对齐 semantic 包：1=function 2=parameter 3=variable。
type SemanticTokenOut struct {
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
	Role       int    `json:"role"`
	Name       string `json:"name,omitempty"`
}

// parseSemanticTokenLegend 从 initialize 结果提取 legend.tokenTypes。
func parseSemanticTokenLegend(initResult json.RawMessage) []string {
	if len(initResult) == 0 {
		return nil
	}
	var root struct {
		Capabilities struct {
			SemanticTokensProvider struct {
				Legend struct {
					TokenTypes []string `json:"tokenTypes"`
				} `json:"legend"`
			} `json:"semanticTokensProvider"`
		} `json:"capabilities"`
	}
	if json.Unmarshal(initResult, &root) != nil {
		return nil
	}
	return root.Capabilities.SemanticTokensProvider.Legend.TokenTypes
}

// semanticRoleForType 把 LSP token type 名映射到本框架的语义角色子集。
func semanticRoleForType(t string) int {
	switch strings.ToLower(t) {
	case "function", "method":
		return 1
	case "parameter":
		return 2
	case "variable", "property", "enummember":
		return 3
	default:
		return 0
	}
}

// SemanticTokens 调用 tsgo 的 textDocument/semanticTokens/full，把 LSP delta 编码
// 解码成 UTF-16 区间 + 语义角色。tsgo 不支持 semanticTokens 时优雅降级返回空
// （不破坏诊断/定义/引用/补全等既有能力）。
func (s *Service) SemanticTokens(uri string) ([]SemanticTokenOut, error) {
	d, err := s.getDoc(uri)
	if err != nil {
		return nil, err
	}
	if len(s.tokenLegend) == 0 {
		return []SemanticTokenOut{}, nil // 能力未声明，直接降级
	}
	raw, err := s.lsp.Call("textDocument/semanticTokens/full", map[string]any{
		"textDocument": map[string]any{"uri": uri},
	}, 30*time.Second)
	if err != nil {
		return []SemanticTokenOut{}, nil // LSP 报错（含 MethodNotFound）→ 降级
	}
	if len(raw) == 0 || string(raw) == "null" {
		return []SemanticTokenOut{}, nil
	}
	var res struct {
		Data []int `json:"data"`
	}
	if json.Unmarshal(raw, &res) != nil || len(res.Data) < 5 {
		return []SemanticTokenOut{}, nil
	}
	// LSP delta 编码：每 5 个一组 [dLine, dStart, length, tokenType, tokenModifiers]。
	// dLine/dStart 是相对上一 token 的增量（同一行 dStart 相对上一 token 起始）。
	out := make([]SemanticTokenOut, 0, len(res.Data)/5)
	line, prevStart := 0, 0
	for i := 0; i+4 < len(res.Data); i += 5 {
		dl, ds, length, tt := res.Data[i], res.Data[i+1], res.Data[i+2], res.Data[i+3]
		if dl > 0 {
			line += dl
			prevStart = 0
		}
		startChar := prevStart + ds
		prevStart = startChar
		if tt < 0 || tt >= len(s.tokenLegend) || length <= 0 {
			continue
		}
		role := semanticRoleForType(s.tokenLegend[tt])
		if role == 0 {
			continue
		}
		start := LspOffsetForPosition(d.text, LspPosition{Line: line, Character: startChar})
		end := LspOffsetForPosition(d.text, LspPosition{Line: line, Character: startChar + length})
		if end > len(d.text) {
			end = len(d.text)
		}
		name := ""
		if start >= 0 && end <= len(d.text) && start < end {
			name = d.text[start:end]
		}
		out = append(out, SemanticTokenOut{StartUtf16: start, EndUtf16: end, Role: role, Name: name})
	}
	return out, nil
}
