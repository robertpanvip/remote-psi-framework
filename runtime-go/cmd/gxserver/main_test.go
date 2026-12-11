package main

import (
	"encoding/json"
	"runtime"
	"strings"
	"testing"

	"remote-psi/runtime-go/gx"
	"remote-psi/runtime-go/semantic"
)

const protoSample = `package main

pub func Greet(name string) string { return name }
func main() { let x = Greet("hi"); Greet(x) }
`

func newTestServer(t *testing.T) (*server, string) {
	t.Helper()
	s := &server{svc: gx.NewService(t.TempDir()), docURI: map[uint64]string{}}
	uri := "file:///gx/proto.gx"
	r := s.dispatch(&command{
		Op: "OPEN_DOCUMENT", URI: uri, Text: protoSample,
		Version: 3, SnapshotID: 9001, DocumentID: 7001,
	})
	if !r.OK {
		t.Fatalf("OPEN_DOCUMENT failed: %s", r.Error)
	}
	if r.LanguageID != 6 || r.NodeCount <= 0 || r.SnapshotPath == "" {
		t.Fatalf("OPEN_DOCUMENT meta bad: %+v", r)
	}
	return s, uri
}

// TestClientWireContract 固化 TcpSemanticRpcClient 依赖的关键字段契约。
// 任何一个字段改名都会让 Kotlin 侧读到 0/空，链路静默失效——这是必须守住的 ABI。
func TestClientWireContract(t *testing.T) {
	s, uri := newTestServer(t)

	// RESOLVE 必须回 targetNodeId（客户端读它，不是 definition）。
	def := s.dispatch(&command{Op: "DEFINITION", URI: uri, Line: 3, ByteCol: 24})
	if !def.OK || def.Definition == nil || def.Definition.Name != "Greet" {
		t.Fatalf("DEFINITION = %+v", def)
	}
	defID := def.Definition.NodeID

	// FIND_USAGES 客户端只带 documentId（不带 uri），必须反查成功。
	usages := s.dispatch(&command{Op: "FIND_USAGES", DocumentID: 7001, NodeID: flexUint64(defID)})
	if !usages.OK || len(usages.Usages) != 2 {
		t.Fatalf("FIND_USAGES = %+v, want 2 usages", usages)
	}

	// RESOLVE 客户端传的是引用节点（byId 树上被点击的标识符），不是定义节点。
	refID := usages.Usages[0]
	resolve := s.dispatch(&command{Op: "RESOLVE", URI: uri, NodeID: flexUint64(refID)})
	if !resolve.OK || resolve.TargetNodeID == 0 || resolve.TargetNodeID != defID {
		t.Fatalf("RESOLVE targetNodeId = %d, want %d (%+v)", resolve.TargetNodeID, defID, resolve)
	}
	b, _ := json.Marshal(resolve)
	if !strings.Contains(string(b), `"targetNodeId"`) {
		t.Fatalf("RESOLVE response missing targetNodeId: %s", b)
	}

	// HOVER 客户端发 offsetUtf16 并读 hover.contents。
	off := utf16OffsetOf(protoSample, 3, 24)
	hover := s.dispatch(&command{Op: "HOVER", URI: uri, OffsetUtf16: off})
	if !hover.OK || hover.Hover == nil || hover.Hover.Contents == "" {
		t.Fatalf("HOVER = %+v, want non-empty contents", hover)
	}
	if hover.Hover.Name != "Greet" {
		t.Errorf("hover name = %q, want Greet", hover.Hover.Name)
	}
	b, _ = json.Marshal(hover)
	if !strings.Contains(string(b), `"contents"`) {
		t.Fatalf("HOVER response missing contents: %s", b)
	}
}

func TestDispatchByIDPath(t *testing.T) {
	s, uri := newTestServer(t)
	def := s.dispatch(&command{Op: "DEFINITION", URI: uri, Line: 3, ByteCol: 24})
	defID := def.Definition.NodeID

	hover := s.dispatch(&command{Op: "HOVER_BY_ID", URI: uri, NodeID: flexUint64(defID)})
	if !hover.OK || hover.Hover == nil || hover.Hover.Name != "Greet" {
		t.Fatalf("HOVER_BY_ID = %+v", hover)
	}
	ren := s.dispatch(&command{Op: "RENAME", URI: uri, NodeID: flexUint64(defID), NewName: "Salute"})
	if !ren.OK || len(ren.Edits) != 3 {
		t.Fatalf("RENAME = %+v, want 3 edits", ren)
	}
	for _, e := range ren.Edits {
		if e.Replacement != "Salute" {
			t.Errorf("replacement = %q", e.Replacement)
		}
	}
}

func TestDispatchPositionPath(t *testing.T) {
	s, uri := newTestServer(t)
	hover := s.dispatch(&command{Op: "HOVER", URI: uri, OffsetUtf16: utf16OffsetOf(protoSample, 3, 24)})
	if !hover.OK || hover.Hover == nil || hover.Hover.Name != "Greet" {
		t.Fatalf("HOVER = %+v", hover)
	}
	refs := s.dispatch(&command{Op: "REFERENCES", URI: uri, Line: 3, ByteCol: 24})
	if !refs.OK || len(refs.References) != 2 {
		t.Fatalf("REFERENCES = %+v, want 2", refs)
	}
	toks := s.dispatch(&command{Op: "SEMANTIC_TOKENS", URI: uri})
	if !toks.OK || len(toks.SemanticTokens) == 0 {
		t.Fatal("SEMANTIC_TOKENS empty")
	}
	seen := false
	for _, tk := range toks.SemanticTokens {
		if tk.Name == "Greet" && tk.Role == semantic.RoleFunction {
			seen = true
		}
	}
	if !seen {
		t.Error("no Greet function semantic token")
	}
}

func TestDispatchEmptyOps(t *testing.T) {
	s, uri := newTestServer(t)
	for _, op := range []string{"DIAGNOSE", "COMPLETE"} {
		r := s.dispatch(&command{Op: op, URI: uri})
		if !r.OK {
			t.Errorf("%s should return ok (empty), got %+v", op, r)
		}
	}
}

func TestDispatchStaleRejected(t *testing.T) {
	s, uri := newTestServer(t)
	r := s.dispatch(&command{Op: "SEMANTIC_TOKENS", URI: uri, ExpectedVersion: 2})
	if r.OK || !strings.Contains(r.Error, "stale") {
		t.Fatalf("stale request not rejected: %+v", r)
	}
	r = s.dispatch(&command{Op: "SEMANTIC_TOKENS", URI: uri, ExpectedVersion: 3})
	if !r.OK {
		t.Fatalf("matching version rejected: %s", r.Error)
	}
}

func TestDispatchUnknownOp(t *testing.T) {
	s, uri := newTestServer(t)
	if r := s.dispatch(&command{Op: "NOPE", URI: uri}); r.OK {
		t.Fatal("unknown op should fail")
	}
}

func TestUtf16ToLineCol(t *testing.T) {
	src := "package main\n\nlet x = 1\n"
	// "package main"(12) + \n + \n = 14 code units，offset 14 落在第 2 行行首。
	if l, c := utf16ToLineCol(src, 14); l != 2 || c != 0 {
		t.Errorf("offset 14 = (%d,%d), want (2,0)", l, c)
	}
	// 非 BMP emoji = 2 UTF-16 code unit / 4 字节。
	s2 := "a😀b\nfoo"
	if l, c := utf16ToLineCol(s2, 4); l != 0 || c != 6 {
		t.Errorf("emoji offset 4 = (%d,%d), want (0,6)", l, c)
	}
	if l, c := utf16ToLineCol(s2, 5); l != 1 || c != 0 {
		t.Errorf("emoji offset 5 = (%d,%d), want (1,0)", l, c)
	}
}

func TestFlexUint64String(t *testing.T) {
	var v flexUint64
	if err := v.UnmarshalJSON([]byte(`"18446744073709551615"`)); err != nil {
		t.Fatal(err)
	}
	if v.u64() != ^uint64(0) {
		t.Fatalf("v = %d", v.u64())
	}
}

// TestStdHoverWire 固化跨包 std 符号 hover 的线协议：IDE 发 HOVER(offsetUtf16)，
// 响应 hover.contents 必须带 go/types 真实签名（fmt.Sprintf）。这是 GUI 里
// "提示是否正确" 的数据源契约，缺字段会让 Kotlin 缓存落空、提示为空。
func TestStdHoverWire(t *testing.T) {
	if runtime.GOROOT() == "" {
		t.Skip("无 GOROOT")
	}
	stdSrc := "package main\n\nimport \"fmt\"\n\npub func Greet(n string) string { return fmt.Sprintf(\"Hi %s\", n) }\n"
	s := &server{svc: gx.NewService(t.TempDir()), docURI: map[uint64]string{}}
	uri := "file:///gx/stdhover.gx"
	r := s.dispatch(&command{Op: "OPEN_DOCUMENT", URI: uri, Text: stdSrc,
		Version: 1, SnapshotID: 9101, DocumentID: 8101})
	if !r.OK {
		t.Fatalf("OPEN_DOCUMENT: %s", r.Error)
	}
	line := 4
	col := strings.Index(stdSrc, "Sprintf") - strings.LastIndex(stdSrc[:strings.Index(stdSrc, "Sprintf")], "\n") + 3
	off := utf16OffsetOf(stdSrc, line, col)
	h := s.dispatch(&command{Op: "HOVER", URI: uri, OffsetUtf16: off})
	if !h.OK || h.Hover == nil {
		t.Fatalf("HOVER = %+v", h)
	}
	if !strings.Contains(h.Hover.Contents, "func(format string, a ...any) string") {
		t.Fatalf("hover.contents 应含 fmt.Sprintf 真实签名，得到 %q", h.Hover.Contents)
	}
	b, _ := json.Marshal(h)
	if !strings.Contains(string(b), `"contents"`) {
		t.Fatalf("HOVER 响应缺 contents: %s", b)
	}
}

// TestStdDefinitionXFileWire 固化 std 符号跨文件跳转的线协议：IDE 发
// DEFINITION_XFILE(offsetUtf16)，响应 fileDefinition 必须带 GOROOT 真实声明的
// file:// URI 与 0 基行列。这是 Ctrl+Click 跳到 fmt/print.go 的数据源契约。
func TestStdDefinitionXFileWire(t *testing.T) {
	if runtime.GOROOT() == "" {
		t.Skip("无 GOROOT")
	}
	stdSrc := "package main\n\nimport \"fmt\"\n\npub func Greet(n string) string { return fmt.Sprintf(\"Hi %s\", n) }\n"
	s := &server{svc: gx.NewService(t.TempDir()), docURI: map[uint64]string{}}
	uri := "file:///gx/stddef.gx"
	r := s.dispatch(&command{Op: "OPEN_DOCUMENT", URI: uri, Text: stdSrc,
		Version: 1, SnapshotID: 9201, DocumentID: 8201})
	if !r.OK {
		t.Fatalf("OPEN_DOCUMENT: %s", r.Error)
	}
	line := 4
	col := strings.Index(stdSrc, "Sprintf") - strings.LastIndex(stdSrc[:strings.Index(stdSrc, "Sprintf")], "\n") + 3
	off := utf16OffsetOf(stdSrc, line, col)
	d := s.dispatch(&command{Op: "DEFINITION_XFILE", URI: uri, OffsetUtf16: off})
	if !d.OK || d.FileDefinition == nil {
		t.Fatalf("DEFINITION_XFILE = %+v", d)
	}
	fd := d.FileDefinition
	if !strings.HasPrefix(fd.URI, "file://") || !strings.Contains(fd.URI, "fmt/print.go") {
		t.Fatalf("应返回 GOROOT fmt/print.go 的 file:// URI，得到 %q", fd.URI)
	}
	if fd.Line < 0 || fd.Col < 0 {
		t.Fatalf("外部定义行列应 0 基非负，得到 line=%d col=%d", fd.Line, fd.Col)
	}
	b, _ := json.Marshal(d)
	if !strings.Contains(string(b), `"uri"`) || !strings.Contains(string(b), `"line"`) {
		t.Fatalf("DEFINITION_XFILE 响应缺 uri/line: %s", b)
	}
}

// utf16OffsetOf 把 (line,byteCol) 转成 UTF-16 offset（本样本全 ASCII，等价字节偏移）。
func utf16OffsetOf(src string, line, col int) int {
	off := 0
	curLine := 0
	for i := 0; i < len(src) && curLine < line; i++ {
		if src[i] == '\n' {
			curLine++
		}
		off = i + 1
	}
	return off + col
}
