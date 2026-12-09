//go:build tsgo_inproc
// +build tsgo_inproc

// Package inproc 是「进程内直调 tsgo 语义引擎」的实现。
//
// 它不启动任何 LSP/tsc 子进程、不使用 stdio/网络，直接在同进程内调用 fork 仓库的
// internal/ls.LanguageService（LSP 服务器背后的同一份语义实现），把结果转换为本框架
// 的纯数据契约：(UTF-16 offset + nodeId)。
//
// 编译方式：源码默认带 build tag `tsgo_inproc`，只有被拷进 fork 仓库（module
// github.com/microsoft/typescript-go）内部、且带该 tag 时才编译——因为 internal/* 只能
// 在该 module 树内导入。详见 build-in-fork.sh。
//
// 契约对齐：本包输出的 DiagnosticOut / DefinitionOut / ReferenceOut / TextEditOut /
// CompletionOut / SemanticTokenOut 与 runtime-go/tsgo/service.go 中的同名结构字段一致，
// 因此 cmd/tsgoserver 的 TCP 响应与 Java TcpSemanticRpcClient 都无需改动。
package inproc

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"sync"

	"github.com/microsoft/typescript-go/internal/core"
	"github.com/microsoft/typescript-go/internal/ls"
	"github.com/microsoft/typescript-go/internal/ls/lsutil"
	"github.com/microsoft/typescript-go/internal/lsp/lsproto"
	"github.com/microsoft/typescript-go/internal/project"
	"github.com/microsoft/typescript-go/internal/testutil/projecttestutil"
)

// ── 契约数据结构（字段与 tsgo/service.go 对齐） ──────────────────────────────

type DiagnosticOut struct {
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
	Severity   int    `json:"severity"`
	Message    string `json:"message"`
	Code       string `json:"code,omitempty"`
	Source     string `json:"source,omitempty"`
}

type DefinitionOut struct {
	URI        string `json:"uri"`
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
	NodeID     uint64 `json:"nodeId,omitempty"`
}

type ReferenceOut struct {
	URI        string `json:"uri"`
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
	NodeID     uint64 `json:"nodeId,omitempty"`
}

type TextEditOut struct {
	StartUtf16  int    `json:"startUtf16"`
	EndUtf16    int    `json:"endUtf16"`
	Replacement string `json:"replacement"`
}

type CompletionOut struct {
	Label    string `json:"label"`
	Kind     int    `json:"kind,omitempty"`
	Detail   string `json:"detail,omitempty"`
	SortText string `json:"sortText,omitempty"`
}

type SemanticTokenOut struct {
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
	Role       int    `json:"role"`
	Name       string `json:"name,omitempty"`
}

// HoverOut 是悬停提示：Contents 为渲染后的纯文本（取 hover.contents 的
// MarkupContent.Value / string / markedString 首段），Range 为被悬停符号的 UTF-16 区间。
// 字段与 tsgo/service.go 的 HoverOut 对齐。
type HoverOut struct {
	Contents   string `json:"contents"`
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
}

// SignatureHelpOut 是签名帮助：Label 为函数签名文本，ActiveParameter 为当前参数下标。
type SignatureHelpOut struct {
	Label           string `json:"label"`
	ActiveParameter int    `json:"activeParameter,omitempty"`
}

// SymbolOut 是文档符号（大纲）：Name + Kind + UTF-16 区间。
type SymbolOut struct {
	Name       string `json:"name"`
	Kind       int    `json:"kind"`
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
}

// FoldingRangeOut 是可折叠区间（行号，0-based）。
type FoldingRangeOut struct {
	StartLine int `json:"startLine"`
	EndLine   int `json:"endLine"`
}

// TypeDefinitionOut 是类型定义跳转目标（UTF-16 区间）。
type TypeDefinitionOut struct {
	StartUtf16 int `json:"startUtf16"`
	EndUtf16   int `json:"endUtf16"`
}

// ImplementationOut 是实现跳转目标（UTF-16 区间 + nodeId）。
// 字段与 tsgo/service.go 的 ImplementationOut 对齐。
type ImplementationOut struct {
	URI        string `json:"uri"`
	StartUtf16 int    `json:"startUtf16"`
	EndUtf16   int    `json:"endUtf16"`
	NodeID     uint64 `json:"nodeId,omitempty"`
}

// InlayHintOut 是内联提示：PositionUtf16 为插入点、Label 为展示文本、
// Kind 为 1=类型 / 2=参数名（与 LSP InlayHintKind 对齐）、NodeID 为插入点节点身份。
type InlayHintOut struct {
	PositionUtf16 int    `json:"positionUtf16"`
	Label         string `json:"label"`
	Kind          int    `json:"kind,omitempty"`
	NodeID        uint64 `json:"nodeId,omitempty"`
}

// ── Engine ────────────────────────────────────────────────────────────────────

type docState struct {
	uri     string
	text    string
	version uint64
}

// Engine 持有 tsgo 的进程内 project.Session。所有语义调用都直接落在同进程内，
// 无 RPC / 序列化 / 子进程。mu 保护并发文档更新与查询（project.Session 自身线程安全，
// 这里主要保护 docs 映射与 version 校验）。
type Engine struct {
	mu      sync.RWMutex
	session *project.Session
	ctx     context.Context
	docs    map[string]*docState
}

// NewEngine 在进程内构造 tsgo project.Session（无子进程）。
func NewEngine() *Engine {
	session, _ := projecttestutil.Setup(map[string]any{})
	// inlay hints 默认全部关闭（isAnyInlayHintEnabled 会直接返回空结果）。
	// 显式开启参数名 / 变量类型 / 返回类型三类提示，供 InlayHints 契约回归。
	prefs := lsutil.NewDefaultUserPreferences()
	prefs.InlayHints.IncludeInlayParameterNameHints = lsutil.IncludeInlayParameterNameHintsAll
	prefs.InlayHints.IncludeInlayVariableTypeHints = core.TSTrue
	prefs.InlayHints.IncludeInlayFunctionLikeReturnTypeHints = core.TSTrue
	session.Configure(prefs)
	ctx := lsproto.WithClientCapabilities(
		projecttestutil.WithRequestID(context.Background()),
		&lsproto.ResolvedClientCapabilities{})
	return &Engine{session: session, ctx: ctx, docs: map[string]*docState{}}
}

// OpenDocument 把文档喂给进程内引擎（等价 LSP didOpen/didChange）。
// 每个文档放在独立的 inferred project 下（用 URI 派生的唯一路径），避免多文档互相污染。
func (e *Engine) OpenDocument(uri, text string, version uint64) error {
	if uri == "" || text == "" {
		return fmt.Errorf("uri and text are required")
	}
	fileName := fileNameForURI(uri)
	e.session.DidOpenFile(e.ctx, lsproto.DocumentUri(uri), int32(version), text, lsproto.LanguageKindTypeScript)

	e.mu.Lock()
	e.docs[uri] = &docState{uri: uri, text: text, version: version}
	e.mu.Unlock()
	_ = fileName
	return nil
}

func (e *Engine) doc(uri string) (*docState, error) {
	e.mu.RLock()
	defer e.mu.RUnlock()
	d, ok := e.docs[uri]
	if !ok {
		return nil, fmt.Errorf("document not open: %s", uri)
	}
	return d, nil
}

// checkVersion 实现契约的版本校验：过期请求直接拒绝，不用旧结果回退。
func (e *Engine) checkVersion(uri string, expected uint64) (*docState, error) {
	d, err := e.doc(uri)
	if err != nil {
		return nil, err
	}
	if expected != 0 && expected != d.version {
		return nil, fmt.Errorf("stale version: expected %d, current %d", expected, d.version)
	}
	return d, nil
}

func (e *Engine) languageService(uri string) (*ls.LanguageService, error) {
	svc, err := e.session.GetLanguageService(e.ctx, lsproto.DocumentUri(uri))
	if err != nil {
		return nil, err
	}
	return svc, nil
}

// ── 契约函数 ─────────────────────────────────────────────────────────────────

func (e *Engine) Diagnose(uri string, expected uint64) ([]DiagnosticOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	resp, err := svc.ProvideDiagnostics(e.ctx, lsproto.DocumentUri(uri))
	if err != nil {
		return nil, err
	}
	items := extractDiagnostics(resp)
	out := make([]DiagnosticOut, 0, len(items))
	for _, it := range items {
		s, en := lspRangeToOffsets(d.text, it.Range)
		sev := 0
		if it.Severity != nil {
			sev = int(*it.Severity)
		}
		out = append(out, DiagnosticOut{
			StartUtf16: s, EndUtf16: en,
			Severity: sev, Message: diagMessage(it.Message), Code: codeOf(it.Code),
		})
	}
	return out, nil
}

func (e *Engine) Definition(uri string, offUtf16 int, expected uint64) (*DefinitionOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	pos := lspPositionForOffset(d.text, offUtf16)
	resp, err := svc.ProvideDefinition(e.ctx, lsproto.DocumentUri(uri), pos)
	if err != nil {
		return nil, err
	}
	locs := extractLocations(resp)
	if len(locs) == 0 {
		return nil, nil
	}
	loc := locs[0]
	targetURI := string(loc.Uri)
	targetText := d.text
	if targetURI != uri {
		if td, e2 := e.doc(targetURI); e2 == nil {
			targetText = td.text
		}
	}
	s, en := lspRangeToOffsets(targetText, loc.Range)
	nodeID := stableNodeID(targetURI, s)
	return &DefinitionOut{URI: targetURI, StartUtf16: s, EndUtf16: en, NodeID: nodeID}, nil
}

func (e *Engine) References(uri string, offUtf16 int, expected uint64, includeDecl bool) ([]ReferenceOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	pos := lspPositionForOffset(d.text, offUtf16)
	resp, err := svc.ProvideReferences(e.ctx, &lsproto.ReferenceParams{
		TextDocument: lsproto.TextDocumentIdentifier{Uri: lsproto.DocumentUri(uri)},
		Position:     pos,
		Context:      &lsproto.ReferenceContext{IncludeDeclaration: includeDecl},
	}, nil)
	if err != nil {
		return nil, err
	}
	locs := []lsproto.Location{}
	if resp.Locations != nil {
		locs = *resp.Locations
	}
	out := make([]ReferenceOut, 0, len(locs))
	for _, loc := range locs {
		tURI := string(loc.Uri)
		tText := d.text
		if tURI != uri {
			if td, e2 := e.doc(tURI); e2 == nil {
				tText = td.text
			}
		}
		s, en := lspRangeToOffsets(tText, loc.Range)
		out = append(out, ReferenceOut{URI: tURI, StartUtf16: s, EndUtf16: en, NodeID: stableNodeID(tURI, s)})
	}
	return out, nil
}

func (e *Engine) Rename(uri string, offUtf16 int, newName string, expected uint64) ([]TextEditOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	pos := lspPositionForOffset(d.text, offUtf16)
	resp, err := svc.ProvideRename(e.ctx, &lsproto.RenameParams{
		TextDocument: lsproto.TextDocumentIdentifier{Uri: lsproto.DocumentUri(uri)},
		Position:     pos,
		NewName:      newName,
	}, nil)
	if err != nil {
		return nil, err
	}
	if resp.WorkspaceEdit == nil || resp.WorkspaceEdit.Changes == nil {
		return []TextEditOut{}, nil
	}
	out := make([]TextEditOut, 0)
	for uriStr, edits := range *resp.WorkspaceEdit.Changes {
		tText := d.text
		if uriStr != lsproto.DocumentUri(uri) {
			if td, e2 := e.doc(string(uriStr)); e2 == nil {
				tText = td.text
			}
		}
		for _, ed := range edits {
			s, en := lspRangeToOffsets(tText, ed.Range)
			out = append(out, TextEditOut{StartUtf16: s, EndUtf16: en, Replacement: ed.NewText})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].StartUtf16 > out[j].StartUtf16 })
	return out, nil
}

func (e *Engine) Complete(uri string, offUtf16 int, expected uint64) ([]CompletionOut, error) {
	_, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	file := svc.GetProgram().GetSourceFile(fileNameForURI(uri))
	if file == nil {
		return nil, fmt.Errorf("source file not found: %s", uri)
	}
	// tsgo 的 completion position 用字节偏移（本探针验证 UTF-8 ASCII 场景 = UTF-16）。
	// 非 ASCII 场景需 utf16→byte 换算；此处先用 UTF-16 offset，生产版见 positions.go。
	list, err := svc.GetCompletionsAtPosition(e.ctx, file, offUtf16, nil, true)
	if err != nil || list == nil {
		return nil, err
	}
	out := make([]CompletionOut, 0, len(list.Items))
	for _, it := range list.Items {
		kind := 0
		if it.Kind != nil {
			kind = int(*it.Kind)
		}
		detail, sortText := "", ""
		if it.Detail != nil {
			detail = *it.Detail
		}
		if it.SortText != nil {
			sortText = *it.SortText
		}
		out = append(out, CompletionOut{Label: it.Label, Kind: kind, Detail: detail, SortText: sortText})
	}
	return out, nil
}

func (e *Engine) SemanticTokens(uri string, expected uint64) ([]SemanticTokenOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	// 必须声明 client 支持的 tokenTypes/modifiers legend，否则 fork 的
	// encodeSemanticTokens 会把所有 server token 过滤掉（返回空数组）。
	semCtx := semanticCapabilitiesCtx(e.ctx)
	resp, err := svc.ProvideSemanticTokens(semCtx, lsproto.DocumentUri(uri))
	if err != nil {
		return nil, err
	}
	if resp.SemanticTokens == nil {
		return []SemanticTokenOut{}, nil
	}
	// LSP delta 编码：每 5 个一组 [dLine,dStart,len,tokenType,tokenModifiers]。
	// tokenType 是 semanticCapabilitiesCtx 里声明的 legend 索引，顺序与 fork 的
	// tokenTypes 一致：7=parameter, 8=variable, 9=property, 10=enumMember,
	// 13=function, 14=method。映射成 Java keyOf 认识的 role：
	// 1=function/method, 2=parameter, 3=variable/property/enumMember。
	data := resp.SemanticTokens.Data
	out := make([]SemanticTokenOut, 0, len(data)/5)
	line, prevStart := 0, 0
	for i := 0; i+4 < len(data); i += 5 {
		dl, ds, length, tt := int(data[i]), int(data[i+1]), int(data[i+2]), int(data[i+3])
		if dl > 0 {
			line += dl
			prevStart = 0
		}
		startChar := prevStart + ds
		prevStart = startChar
		role := semanticRoleForTokenType(tt)
		if role == 0 {
			continue
		}
		s := lspOffsetForPosition(d.text, lspPosition{Line: line, Character: startChar})
		en := lspOffsetForPosition(d.text, lspPosition{Line: line, Character: startChar + length})
		name := ""
		if s >= 0 && en <= len(d.text) && s < en {
			name = d.text[s:en]
		}
		out = append(out, SemanticTokenOut{StartUtf16: s, EndUtf16: en, Role: role, Name: name})
	}
	return out, nil
}

// Hover 返回光标处符号的悬停提示文本（quickInfo），并把 hover range 映射成 UTF-16 区间。
func (e *Engine) Hover(uri string, offUtf16 int, expected uint64) (*HoverOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	params := &lsproto.HoverParams{
		TextDocument: lsproto.TextDocumentIdentifier{Uri: lsproto.DocumentUri(uri)},
		Position:     lspPositionForOffset(d.text, offUtf16),
	}
	resp, err := svc.ProvideHover(e.ctx, params)
	if err != nil {
		return nil, err
	}
	if resp.Hover == nil {
		return nil, nil
	}
	h := resp.Hover
	s, en := 0, 0
	if h.Range != nil {
		s, en = lspRangeToOffsets(d.text, *h.Range)
	}
	return &HoverOut{Contents: hoverText(h.Contents), StartUtf16: s, EndUtf16: en}, nil
}

// SignatureHelp 返回光标处调用的函数签名（参数提示）。
func (e *Engine) SignatureHelp(uri string, offUtf16 int, expected uint64) (*SignatureHelpOut, error) {
	if _, err := e.checkVersion(uri, expected); err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	d, _ := e.doc(uri)
	resp, err := svc.ProvideSignatureHelp(e.ctx, lsproto.DocumentUri(uri),
		lspPositionForOffset(d.text, offUtf16), nil)
	if err != nil {
		return nil, err
	}
	if resp.SignatureHelp == nil || len(resp.SignatureHelp.Signatures) == 0 {
		return nil, nil
	}
	sig := resp.SignatureHelp.Signatures[0]
	active := 0
	if resp.SignatureHelp.ActiveParameter.Uinteger != nil {
		active = int(*resp.SignatureHelp.ActiveParameter.Uinteger)
	}
	return &SignatureHelpOut{Label: sig.Label, ActiveParameter: active}, nil
}

// TypeDefinition 返回光标处符号的类型定义跳转目标（UTF-16 区间）。
func (e *Engine) TypeDefinition(uri string, offUtf16 int, expected uint64) (*TypeDefinitionOut, error) {
	if _, err := e.checkVersion(uri, expected); err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	d, _ := e.doc(uri)
	resp, err := svc.ProvideTypeDefinition(e.ctx, lsproto.DocumentUri(uri),
		lspPositionForOffset(d.text, offUtf16))
	if err != nil {
		return nil, err
	}
	// TypeDefinitionResponse 与 DefinitionResponse 是同一 union 别名，复用 extractLocations。
	locs := extractLocations(resp)
	if len(locs) == 0 {
		return nil, nil
	}
	s, en := lspRangeToOffsets(d.text, locs[0].Range)
	return &TypeDefinitionOut{StartUtf16: s, EndUtf16: en}, nil
}

// DocumentSymbols 返回文件的大纲符号（名称/种类/UTF-16 区间）。
func (e *Engine) DocumentSymbols(uri string, expected uint64) ([]SymbolOut, error) {
	if _, err := e.checkVersion(uri, expected); err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	d, _ := e.doc(uri)
	resp, err := svc.ProvideDocumentSymbols(e.ctx, lsproto.DocumentUri(uri))
	if err != nil {
		return nil, err
	}
	out := make([]SymbolOut, 0)
	if resp.SymbolInformations != nil {
		for _, s := range *resp.SymbolInformations {
			s0, e0 := lspRangeToOffsets(d.text, s.Location.Range)
			out = append(out, SymbolOut{Name: s.Name, Kind: int(s.Kind), StartUtf16: s0, EndUtf16: e0})
		}
	}
	if resp.DocumentSymbols != nil {
		for _, s := range *resp.DocumentSymbols {
			s0, e0 := lspRangeToOffsets(d.text, s.Range)
			out = append(out, SymbolOut{Name: s.Name, Kind: int(s.Kind), StartUtf16: s0, EndUtf16: e0})
		}
	}
	return out, nil
}

// FoldingRanges 返回文件可折叠的行区间（0-based）。
func (e *Engine) FoldingRanges(uri string, expected uint64) ([]FoldingRangeOut, error) {
	if _, err := e.checkVersion(uri, expected); err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	resp, err := svc.ProvideFoldingRange(e.ctx, lsproto.DocumentUri(uri))
	if err != nil {
		return nil, err
	}
	out := make([]FoldingRangeOut, 0)
	if resp.FoldingRanges != nil {
		for _, r := range *resp.FoldingRanges {
			out = append(out, FoldingRangeOut{StartLine: int(r.StartLine), EndLine: int(r.EndLine)})
		}
	}
	return out, nil
}

// Format 返回整篇文档的格式化编辑（UTF-16 区间 + 替换文本）。
// 复用 TextEditOut 契约；返回顺序按 offset 降序，便于调用方从后往前应用。
func (e *Engine) Format(uri string, expected uint64) ([]TextEditOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	opts := &lsproto.FormattingOptions{TabSize: 4, InsertSpaces: true}
	resp, err := svc.ProvideFormatDocument(e.ctx, lsproto.DocumentUri(uri), opts)
	if err != nil {
		return nil, err
	}
	out := make([]TextEditOut, 0)
	if resp.TextEdits != nil {
		for _, ed := range *resp.TextEdits {
			if ed == nil {
				continue
			}
			s, en := lspRangeToOffsets(d.text, ed.Range)
			out = append(out, TextEditOut{StartUtf16: s, EndUtf16: en, Replacement: ed.NewText})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].StartUtf16 > out[j].StartUtf16 })
	return out, nil
}

// Implementation 返回光标处符号（接口方法/抽象方法）的实现跳转目标。
// orchestrator 传 nil：handleCrossProject 走单项目路径，无需 CrossProjectOrchestrator。
func (e *Engine) Implementation(uri string, offUtf16 int, expected uint64) ([]ImplementationOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	params := &lsproto.ImplementationParams{
		TextDocument: lsproto.TextDocumentIdentifier{Uri: lsproto.DocumentUri(uri)},
		Position:     lspPositionForOffset(d.text, offUtf16),
	}
	resp, err := svc.ProvideImplementations(e.ctx, params, nil)
	if err != nil {
		return nil, err
	}
	locs := extractLocations(resp)
	out := make([]ImplementationOut, 0, len(locs))
	for _, loc := range locs {
		tURI := string(loc.Uri)
		tText := d.text
		if tURI != uri {
			if td, e2 := e.doc(tURI); e2 == nil {
				tText = td.text
			}
		}
		s, en := lspRangeToOffsets(tText, loc.Range)
		out = append(out, ImplementationOut{URI: tURI, StartUtf16: s, EndUtf16: en, NodeID: stableNodeID(tURI, s)})
	}
	return out, nil
}

// InlayHints 返回全文范围内的内联提示（参数名 / 变量类型 / 返回类型）。
// 偏好在 NewEngine 里已显式开启；Kind 1=类型、2=参数名（LSP InlayHintKind）。
func (e *Engine) InlayHints(uri string, expected uint64) ([]InlayHintOut, error) {
	d, err := e.checkVersion(uri, expected)
	if err != nil {
		return nil, err
	}
	svc, err := e.languageService(uri)
	if err != nil {
		return nil, err
	}
	rng := lsproto.Range{
		Start: lsproto.Position{Line: 0, Character: 0},
		End:   lspPositionForOffset(d.text, len(d.text)),
	}
	resp, err := svc.ProvideInlayHint(e.ctx, &lsproto.InlayHintParams{
		TextDocument: lsproto.TextDocumentIdentifier{Uri: lsproto.DocumentUri(uri)},
		Range:        rng,
	})
	if err != nil {
		return nil, err
	}
	out := make([]InlayHintOut, 0)
	if resp.InlayHints != nil {
		for _, h := range *resp.InlayHints {
			if h == nil {
				continue
			}
			off := lspOffsetForPosition(d.text, lspPosition{Line: int(h.Position.Line), Character: int(h.Position.Character)})
			kind := 0
			if h.Kind != nil {
				kind = int(*h.Kind)
			}
			out = append(out, InlayHintOut{
				PositionUtf16: off,
				Label:         inlayLabelText(h.Label),
				Kind:          kind,
				NodeID:        stableNodeID(uri, off),
			})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].PositionUtf16 < out[j].PositionUtf16 })
	return out, nil
}

func (e *Engine) Close() error {
	if e.session != nil {
		e.session.Close()
	}
	return nil
}

// ── 辅助（与 runtime-go/tsgo/positions.go 等价，自包含以免跨 module 依赖） ──

type lspPosition struct {
	Line      int `json:"line"`
	Character int `json:"character"`
}
type lspRange struct {
	Start lspPosition `json:"start"`
	End   lspPosition `json:"end"`
}

func utf16RuneLen(r rune) int {
	if r > 0xFFFF {
		return 2
	}
	return 1
}

func runeAt(s string, i int) (rune, int) {
	c := s[i]
	switch {
	case c < 0x80:
		return rune(c), 1
	case c&0xE0 == 0xC0 && i+1 < len(s):
		return rune(c&0x1F)<<6 | rune(s[i+1]&0x3F), 2
	case c&0xF0 == 0xE0 && i+2 < len(s):
		return rune(c&0x0F)<<12 | rune(s[i+1]&0x3F)<<6 | rune(s[i+2]&0x3F), 3
	case c&0xF8 == 0xF0 && i+3 < len(s):
		return rune(c&0x07)<<18 | rune(s[i+1]&0x3F)<<12 | rune(s[i+2]&0x3F)<<6 | rune(s[i+3]&0x3F), 4
	default:
		return rune(c), 1
	}
}

func lineLens(src string) []int {
	u16Lens := []int{}
	u16 := 0
	for i := 0; i <= len(src); {
		if i == len(src) {
			u16Lens = append(u16Lens, u16)
			break
		}
		r, size := runeAt(src, i)
		if r == '\n' {
			u16Lens = append(u16Lens, u16)
			u16 = 0
			i++
			continue
		}
		u16 += utf16RuneLen(r)
		i += size
	}
	if len(u16Lens) == 0 {
		u16Lens = append(u16Lens, 0)
	}
	return u16Lens
}

func lspPositionForOffset(src string, off int) lsproto.Position {
	lens := lineLens(src)
	if off < 0 {
		off = 0
	}
	acc, line := 0, 0
	for i, l := range lens {
		if off <= acc+l+1 {
			line = i
			break
		}
		acc += l + 1
		line = i + 1
	}
	if line >= len(lens) {
		line = len(lens) - 1
		acc = 0
		for _, l := range lens[:len(lens)-1] {
			acc += l + 1
		}
	}
	ch := off - acc
	if ch < 0 {
		ch = 0
	}
	if ch > lens[line] {
		ch = lens[line]
	}
	return lsproto.Position{Line: uint32(line), Character: uint32(ch)}
}

func lspOffsetForPosition(src string, p lspPosition) int {
	lens := lineLens(src)
	line := p.Line
	if line >= len(lens) {
		line = len(lens) - 1
	}
	off := 0
	for i := 0; i < line; i++ {
		off += lens[i] + 1
	}
	off += p.Character
	if off > len(src) {
		off = len(src)
	}
	return off
}

func lspRangeToOffsets(src string, r lsproto.Range) (int, int) {
	pr := lspPosition{Line: int(r.Start.Line), Character: int(r.Start.Character)}
	er := lspPosition{Line: int(r.End.Line), Character: int(r.End.Character)}
	s := lspOffsetForPosition(src, pr)
	e := lspOffsetForPosition(src, er)
	if e < s {
		s, e = e, s
	}
	return s, e
}

// fileNameForURI 把 file:// URI 转成 tsgo 内部路径。
func fileNameForURI(uri string) string {
	if strings.HasPrefix(uri, "file://") {
		return strings.TrimPrefix(uri, "file://")
	}
	return uri
}

// stableNodeID 用 (uri, offset) 生成稳定 nodeId，与 token 树坐标一致。
func stableNodeID(uri string, off int) uint64 {
	h := uint64(14695981039346656037)
	for _, b := range []byte(fmt.Sprintf("%s#%d", uri, off)) {
		h ^= uint64(b)
		h *= 1099511628211
	}
	return h
}
