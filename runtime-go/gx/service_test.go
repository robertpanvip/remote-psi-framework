package gx

import (
	"os"
	"testing"

	gxcore "github.com/robertpanvip/gox-core/pkg/gxcore"
	"remote-psi/runtime-go/semantic"
)

// serviceSample 覆盖：函数声明 + 参数、函数体内局部引用、两处跨函数调用。
// 行号（0 基）：8 = `    let x = Greet("hi")`，Greet 起于字节列 12。
const serviceSample = `package main

pub func Greet(name string) string {
    let msg = name
    return msg
}

func main() {
    let x = Greet("hi")
    Greet(x)
}
`

const serviceURI = "file:///gx/service_test.gx"

// openService 打开一份测试文档并返回 service / uri / 语义表。
func openService(t *testing.T, src string) (*Service, string, *semantic.Table) {
	t.Helper()
	svc := NewService(t.TempDir())
	res, err := svc.OpenDocument(serviceURI, src, 7, 1001, 4101)
	if err != nil {
		t.Fatalf("OpenDocument: %v", err)
	}
	if res == nil {
		t.Fatal("OpenDocument returned nil result")
	}
	d, err := svc.getDoc(serviceURI)
	if err != nil {
		t.Fatalf("getDoc: %v", err)
	}
	return svc, serviceURI, d.table
}

func symbolIDs(tbl *semantic.Table, name string, kind int) []uint64 {
	var out []uint64
	for _, s := range tbl.Symbols() {
		if s.Name == name && s.Kind == kind {
			out = append(out, s.NodeID)
		}
	}
	return out
}

func TestServiceOpenDocument(t *testing.T) {
	dir := t.TempDir()
	svc := NewService(dir)
	res, err := svc.OpenDocument(serviceURI, serviceSample, 7, 1001, 4101)
	if err != nil {
		t.Fatal(err)
	}
	if res.DocumentID != 4101 || res.SnapshotID != 1001 || res.Version != 7 {
		t.Errorf("ids: doc=%d snap=%d ver=%d", res.DocumentID, res.SnapshotID, res.Version)
	}
	if res.LanguageID != LanguageIDGX {
		t.Errorf("LanguageID = %d, want %d", res.LanguageID, LanguageIDGX)
	}
	if res.NodeCount <= 0 {
		t.Errorf("NodeCount = %d, want > 0", res.NodeCount)
	}
	if res.SnapshotPath == "" {
		t.Error("SnapshotPath is empty")
	} else if _, err := os.Stat(res.SnapshotPath); err != nil {
		t.Errorf("snapshot not published at %s: %v", res.SnapshotPath, err)
	}
	// 未打开的文档查询应报错。
	if _, err := svc.Hover("file:///gx/missing.gx", 0, 0); err == nil {
		t.Error("query on unopened document should error")
	}
	// 参数校验。
	if _, err := svc.OpenDocument("", serviceSample, 1, 1, 1); err == nil {
		t.Error("empty uri should error")
	}
	if _, err := svc.OpenDocument(serviceURI, serviceSample, 1, 0, 1); err == nil {
		t.Error("zero snapshotID should error")
	}
	if _, err := svc.OpenDocument(serviceURI, serviceSample, 1, 1, 0); err == nil {
		t.Error("zero documentID should error")
	}
}

func TestServiceResolveNodeID(t *testing.T) {
	svc, uri, tbl := openService(t, serviceSample)
	refs := symbolIDs(tbl, "Greet", semantic.KindReference)
	defs := symbolIDs(tbl, "Greet", semantic.KindDefinition)
	if len(refs) != 2 || len(defs) != 1 {
		t.Fatalf("Greet: refs=%d defs=%d, want 2/1", len(refs), len(defs))
	}
	out, err := svc.ResolveNodeID(uri, refs[0])
	if err != nil {
		t.Fatal(err)
	}
	if out == nil {
		t.Fatal("nil resolve result")
	}
	if out.NodeID != defs[0] {
		t.Errorf("resolved node = %d, want definition %d", out.NodeID, defs[0])
	}
	if out.Name != "Greet" {
		t.Errorf("resolved name = %q, want Greet", out.Name)
	}
	if span := out.EndUtf16 - out.StartUtf16; span != uint32(len("Greet")) {
		t.Errorf("resolved span = %d, want %d", span, len("Greet"))
	}
}

func TestServiceFindUsagesNodeID(t *testing.T) {
	svc, uri, tbl := openService(t, serviceSample)
	defs := symbolIDs(tbl, "Greet", semantic.KindDefinition)
	refs := symbolIDs(tbl, "Greet", semantic.KindReference)
	want := map[uint64]bool{}
	for _, r := range refs {
		want[r] = true
	}
	ids, err := svc.FindUsagesNodeID(uri, defs[0])
	if err != nil {
		t.Fatal(err)
	}
	if len(ids) != len(refs) {
		t.Fatalf("FindUsages = %d, want %d", len(ids), len(refs))
	}
	for _, id := range ids {
		if !want[id] {
			t.Errorf("unexpected usage node %d", id)
		}
	}
}

func TestServiceRenameNodeID(t *testing.T) {
	svc, uri, tbl := openService(t, serviceSample)
	defs := symbolIDs(tbl, "Greet", semantic.KindDefinition)
	refs := symbolIDs(tbl, "Greet", semantic.KindReference)
	edits, err := svc.RenameNodeID(uri, defs[0], "Salute")
	if err != nil {
		t.Fatal(err)
	}
	// 1 处声明 + 2 处引用。
	if len(edits) != 1+len(refs) {
		t.Fatalf("rename edits = %d, want %d", len(edits), 1+len(refs))
	}
	for _, e := range edits {
		if e.Replacement != "Salute" {
			t.Errorf("replacement = %q, want Salute", e.Replacement)
		}
		if span := e.EndUtf16 - e.StartUtf16; span != uint32(len("Greet")) {
			t.Errorf("rename span = %d, want %d", span, len("Greet"))
		}
	}
	// 对引用节点 rename 应报错（只接受定义节点）。
	if _, err := svc.RenameNodeID(uri, refs[0], "X"); err == nil {
		t.Error("rename on reference node should error")
	}
}

func TestServiceHoverNodeID(t *testing.T) {
	svc, uri, tbl := openService(t, serviceSample)
	refs := symbolIDs(tbl, "Greet", semantic.KindReference)
	out, err := svc.HoverNodeID(uri, refs[0])
	if err != nil {
		t.Fatal(err)
	}
	if out == nil {
		t.Fatal("nil hover result")
	}
	if out.Name != "Greet" {
		t.Errorf("hover name = %q, want Greet", out.Name)
	}
	if out.Doc == "" && out.TypeText == "" {
		t.Error("hover should carry doc or type text")
	}
	if out.Role != semantic.RoleFunction && out.Role != int(gxcore.RoleFunction) {
		t.Errorf("hover role = %d, want function role", out.Role)
	}
}

func TestServicePositionQueries(t *testing.T) {
	svc, uri, _ := openService(t, serviceSample)
	// Greet("hi") 在行 8，列 14 落在标识符内。
	def, err := svc.Definition(uri, 8, 14)
	if err != nil {
		t.Fatal(err)
	}
	if def == nil || def.Name != "Greet" {
		t.Fatalf("Definition = %+v, want Greet", def)
	}
	h, err := svc.Hover(uri, 8, 14)
	if err != nil {
		t.Fatal(err)
	}
	if h == nil || h.Name != "Greet" {
		t.Fatalf("Hover = %+v, want Greet", h)
	}
	refs, err := svc.References(uri, 8, 14)
	if err != nil {
		t.Fatal(err)
	}
	if len(refs) != 2 {
		t.Fatalf("References = %d, want 2", len(refs))
	}
}

func TestServiceSemanticTokens(t *testing.T) {
	svc, uri, tbl := openService(t, serviceSample)
	tokens, err := svc.SemanticTokens(uri)
	if err != nil {
		t.Fatal(err)
	}
	if len(tokens) == 0 {
		t.Fatal("no semantic tokens")
	}
	if len(tokens) != len(tbl.Symbols()) {
		t.Errorf("tokens = %d, want %d", len(tokens), len(tbl.Symbols()))
	}
	for _, tk := range tokens {
		if tk.Name == "" {
			t.Error("token with empty name")
		}
		if tk.EndUtf16 <= tk.StartUtf16 {
			t.Errorf("invalid token span for %q: [%d,%d)", tk.Name, tk.StartUtf16, tk.EndUtf16)
		}
	}
}

// TestServiceShadowing 是核心价值回归：位置查询与 by-ID 查询都必须跟随
// gxcore 的词法作用域结果，跳到内层局部 x 而非包级同名 x。
func TestServiceShadowing(t *testing.T) {
	const src = `package main

var x = 100
func outer() {
    x := 7
    y := x
    _ = y
}
`
	svc, uri, _ := openService(t, src)
	// gxcore 权威结果：行 5 右侧 x 跳到行 4 的局部声明。
	gxDef := gxcore.NewQuery(src).Definition(5, 9)
	if gxDef == nil || gxDef.Loc.Line != 4 {
		t.Fatalf("gxcore definition = %+v, want line 4", gxDef)
	}
	out, err := svc.Definition(uri, 5, 9)
	if err != nil {
		t.Fatal(err)
	}
	if out == nil {
		t.Fatal("Definition returned nil")
	}
	if out.NodeID != uint64(gxDef.DefID) {
		t.Errorf("service definition node = %d, want gxcore %d", out.NodeID, uint64(gxDef.DefID))
	}
}

// TestServiceFieldAccess 交互实测缺口回归（IDE HOVER/DEFINITION 走本路径）：
// 字段访问 p.Name / p.Age 与对象字面量键 Person{Name:...} 必须能跳到字段声明、
// hover 给出字段名。gxcore.Semantics.resolveFieldBinding 补精确边后此路径应通过。
func TestServiceFieldAccess(t *testing.T) {
	const src = `package main

type Person struct {
	Name string
	Age  int
}

func (p Person) Introduce() string {
	return p.Name + p.Age
}

func main() {
	p := Person{Name: "Alice", Age: 30}
	println(p.Name)
}
`
	svc, uri, _ := openService(t, src)

	// 行 8（0 基）："    return p.Name + p.Age"，Name 起于字节列 11。
	cases := []struct {
		name        string
		line, col   int
		wantName    string
		wantDefLine int
	}{
		{"p.Name selector", 8, 11, "Name", 3},
		{"p.Age selector", 8, 19, "Age", 4},
		{"Person{Name:} key", 12, 14, "Name", 3},
	}
	for _, c := range cases {
		def, err := svc.Definition(uri, c.line, c.col)
		if err != nil {
			t.Fatalf("%s Definition: %v", c.name, err)
		}
		if def == nil {
			t.Fatalf("%s Definition returned nil (gap not fixed)", c.name)
		}
		if def.Name != c.wantName {
			t.Errorf("%s def name = %q, want %q", c.name, def.Name, c.wantName)
		}
		h, err := svc.Hover(uri, c.line, c.col)
		if err != nil {
			t.Fatalf("%s Hover: %v", c.name, err)
		}
		if h == nil || h.Name != c.wantName {
			t.Errorf("%s hover = %+v, want name %q", c.name, h, c.wantName)
		}
	}
}
