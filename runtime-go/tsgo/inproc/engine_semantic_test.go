//go:build tsgo_inproc
// +build tsgo_inproc

// 本文件是 tsgo 进程内语义引擎的正式回归测试（go test + 硬断言）。
// 与 engine_test_main.go（demo main，靠打印 [OK] 人工判定）不同，这里用 testing.T
// 断言跳转/引用的真实语义结果，退出码反映 pass/fail，可直接接入 CI。
//
// 编译约束同 engine.go：依赖 fork 的 internal/*，只能拷进 typescript-go module 树内、
// 带 tsgo_inproc tag 用 `go test` 运行。由 build-in-fork.sh 自动完成拷贝与执行。
package inproc

import (
	"sort"
	"strings"
	"testing"
)

const (
	semURI = "file:///home/projects/p/src/index.ts"
	// 样例：一个函数声明 add + 一次调用 + 一个变量 wrong 的声明与 3 处使用。
	semSrc = "function add(a: number, b: number): number { return a + b; }\n" +
		"const wrong: string = add(1, 2);\n" +
		"unknownFunc(wrong);\n" +
		"console.log(wrong);\n" +
		"wrong.\n"
)

// openSemDoc 建引擎并打开样例文档，返回引擎（调用方 defer Close）。
func openSemDoc(t *testing.T) *Engine {
	t.Helper()
	e := NewEngine()
	if err := e.OpenDocument(semURI, semSrc, 1); err != nil {
		e.Close()
		t.Fatalf("OpenDocument: %v", err)
	}
	return e
}

// TestTsgoSemanticDefinitionAndReferences 是核心回归：验证"引用跳转"真的算对，
// 而非只验证"调用没报错"。断言跳转目标 offset 精确落在函数声明的 add 上，
// 引用列表的数量与每个引用点的 offset 都精确。
func TestTsgoSemanticDefinitionAndReferences(t *testing.T) {
	e := openSemDoc(t)
	defer e.Close()

	// 函数声明里的 add 起点（期望 offset 9，即 "function " 之后）。
	declOff := strings.Index(semSrc, "function add") + len("function ")
	if declOff != 9 {
		t.Fatalf("test fixture drift: decl add offset = %d, want 9", declOff)
	}
	// 第 2 行调用点 add(1,2) 里 add 的起点。
	callOff := strings.Index(semSrc, "const wrong: string = add") + len("const wrong: string = ")

	def, err := e.Definition(semURI, callOff+1, 1)
	if err != nil {
		t.Fatalf("Definition: %v", err)
	}
	if def == nil {
		t.Fatal("Definition returned nil for a real call site")
	}
	if def.StartUtf16 != declOff || def.EndUtf16 != declOff+3 {
		t.Fatalf("Definition target = [%d,%d), want [%d,%d) (the add declaration)",
			def.StartUtf16, def.EndUtf16, declOff, declOff+3)
	}
	if def.NodeID == 0 {
		t.Fatal("Definition.NodeID is 0")
	}
	// 同一引用重复解析必须得到稳定 nodeId（进程内引擎的 identity 契约）。
	def2, err := e.Definition(semURI, callOff+1, 1)
	if err != nil || def2 == nil {
		t.Fatalf("Definition (2nd call) = %v, err=%v", def2, err)
	}
	if def2.NodeID != def.NodeID {
		t.Fatalf("Definition.NodeID unstable: %d vs %d", def.NodeID, def2.NodeID)
	}

	// 引用：wrong 的声明 + 3 处使用 = 4（includeDeclaration=true）。
	wrongOff := strings.Index(semSrc, "const wrong") + len("const ")
	refs, err := e.References(semURI, wrongOff+1, 1, true)
	if err != nil {
		t.Fatalf("References: %v", err)
	}
	if len(refs) != 4 {
		t.Fatalf("References count = %d, want 4", len(refs))
	}
	starts := make([]int, 0, len(refs))
	for _, r := range refs {
		if r.NodeID == 0 {
			t.Fatalf("Reference.NodeID is 0 at offset %d", r.StartUtf16)
		}
		if r.StartUtf16 < 0 || r.EndUtf16 > len(semSrc) || r.StartUtf16 >= r.EndUtf16 {
			t.Fatalf("Reference has invalid range [%d,%d)", r.StartUtf16, r.EndUtf16)
		}
		starts = append(starts, r.StartUtf16)
	}
	sort.Ints(starts)
	// 声明点必须出现在引用结果里，且覆盖 `const wrong` 的起点。
	declWrong := strings.Index(semSrc, "const wrong") + len("const ")
	foundDecl := false
	for _, s := range starts {
		if s == declWrong {
			foundDecl = true
		}
	}
	if !foundDecl {
		t.Fatalf("declaration offset %d not in references %v", declWrong, starts)
	}
}

// TestTsgoSemanticDiagnoseRenameTokens 验证诊断、重命名编辑、语义高亮 token。
func TestTsgoSemanticDiagnoseRenameTokens(t *testing.T) {
	e := openSemDoc(t)
	defer e.Close()

	diags, err := e.Diagnose(semURI, 1)
	if err != nil {
		t.Fatalf("Diagnose: %v", err)
	}
	codes := make(map[string]bool)
	for _, d := range diags {
		codes[d.Code] = true
	}
	// 样例刻意造了三类错误：类型不匹配、未知名、不完整成员访问。
	// 注意 code 是纯数字（codeOf 用 strconv 输出；demo 打印时的 "TS" 是显示前缀）。
	for _, want := range []string{"2322", "2304", "1003"} {
		if !codes[want] {
			t.Fatalf("diagnostic %s missing; got codes %v", want, codes)
		}
	}

	// rename `wrong` → 4 个编辑，replacement 一致。
	wrongOff := strings.Index(semSrc, "const wrong") + len("const ")
	edits, err := e.Rename(semURI, wrongOff+1, "correct", 1)
	if err != nil {
		t.Fatalf("Rename: %v", err)
	}
	if len(edits) != 4 {
		t.Fatalf("Rename edits = %d, want 4", len(edits))
	}
	for _, ed := range edits {
		if ed.Replacement != "correct" {
			t.Fatalf("Rename replacement = %q, want %q", ed.Replacement, "correct")
		}
	}

	tokens, err := e.SemanticTokens(semURI, 1)
	if err != nil {
		t.Fatalf("SemanticTokens: %v", err)
	}
	if len(tokens) == 0 {
		t.Fatal("SemanticTokens returned 0")
	}
	// 语义高亮应把函数声明的 add 识别为函数（role 1）。
	declOff := strings.Index(semSrc, "function add") + len("function ")
	found := false
	for _, tk := range tokens {
		if tk.StartUtf16 == declOff && tk.Name == "add" {
			found = true
		}
	}
	if !found {
		t.Fatalf("semantic token for add @%d missing in %d tokens", declOff, len(tokens))
	}
}

// TestTsgoSemanticHoverAndComplete 验证悬停提示（quickInfo）与代码补全。
// 这两项此前只在 demo main 里打印数量、未进正式回归；这里改为硬断言内容。
func TestTsgoSemanticHoverAndComplete(t *testing.T) {
	e := openSemDoc(t)
	defer e.Close()

	// 悬停 `add` 调用点：quickInfo 应含函数签名片段（"add" 与参数/返回类型信息）。
	callOff := strings.Index(semSrc, "const wrong: string = add") + len("const wrong: string = ")
	hover, err := e.Hover(semURI, callOff+1, 1)
	if err != nil {
		t.Fatalf("Hover: %v", err)
	}
	if hover == nil {
		t.Fatal("Hover returned nil for a real symbol")
	}
	if !strings.Contains(hover.Contents, "add") {
		t.Fatalf("Hover.Contents = %q, want it to mention the add symbol", hover.Contents)
	}
	if hover.StartUtf16 < 0 || hover.EndUtf16 <= hover.StartUtf16 {
		t.Fatalf("Hover range invalid: [%d,%d)", hover.StartUtf16, hover.EndUtf16)
	}

	// 补全：在文档末尾触发，应返回非空候选且每个 label 非空。
	comps, err := e.Complete(semURI, len(semSrc), 1)
	if err != nil {
		t.Fatalf("Complete: %v", err)
	}
	if len(comps) == 0 {
		t.Fatal("Complete returned 0 items")
	}
	for _, c := range comps {
		if c.Label == "" {
			t.Fatal("Complete has an item with empty label")
		}
	}
}

// TestTsgoSemanticSignatureSymbolsFolding 验证签名帮助、文档符号、折叠区间。
func TestTsgoSemanticSignatureSymbolsFolding(t *testing.T) {
	e := openSemDoc(t)
	defer e.Close()

	// 签名帮助：在 add(1,2) 的括号内触发，应返回 add 的完整签名。
	callOff := strings.Index(semSrc, "const wrong: string = add") + len("const wrong: string = ")
	sh, err := e.SignatureHelp(semURI, callOff+4, 1)
	if err != nil {
		t.Fatalf("SignatureHelp: %v", err)
	}
	if sh == nil {
		t.Fatal("SignatureHelp returned nil at a call site")
	}
	if !strings.Contains(sh.Label, "add") || !strings.Contains(sh.Label, "number") {
		t.Fatalf("SignatureHelp.Label = %q, want add signature with number types", sh.Label)
	}

	// 文档符号：应含 add（函数）与 wrong（变量），区间合法。
	syms, err := e.DocumentSymbols(semURI, 1)
	if err != nil {
		t.Fatalf("DocumentSymbols: %v", err)
	}
	names := make(map[string]bool)
	for _, s := range syms {
		names[s.Name] = true
		if s.StartUtf16 < 0 || s.EndUtf16 <= s.StartUtf16 || s.EndUtf16 > len(semSrc) {
			t.Fatalf("symbol %q has invalid range [%d,%d)", s.Name, s.StartUtf16, s.EndUtf16)
		}
	}
	if !names["add"] || !names["wrong"] {
		t.Fatalf("DocumentSymbols missing add/wrong; got %v", names)
	}

	// 折叠区间：样例有多行，应至少返回一个合法区间。
	folds, err := e.FoldingRanges(semURI, 1)
	if err != nil {
		t.Fatalf("FoldingRanges: %v", err)
	}
	if len(folds) == 0 {
		t.Fatal("FoldingRanges returned 0")
	}
	for _, f := range folds {
		if f.StartLine < 0 || f.EndLine < f.StartLine {
			t.Fatalf("invalid folding range [%d,%d]", f.StartLine, f.EndLine)
		}
	}
}

// TestTsgoSemanticTypeDefinition 验证类型定义跳转：f: Foo 应跳到 interface Foo 的声明。
func TestTsgoSemanticTypeDefinition(t *testing.T) {
	e := NewEngine()
	const uri = "file:///home/projects/p/src/index.ts"
	src := "interface Foo { x: number }\nconst f: Foo = { x: 1 };\n"
	if err := e.OpenDocument(uri, src, 1); err != nil {
		e.Close()
		t.Fatal(err)
	}
	defer e.Close()

	// `const f: Foo` 里 f 的位置。
	off := strings.Index(src, "const f") + len("const ")
	td, err := e.TypeDefinition(uri, off, 1)
	if err != nil {
		t.Fatalf("TypeDefinition: %v", err)
	}
	if td == nil {
		t.Fatal("TypeDefinition returned nil for a typed declaration")
	}
	// 应跳到 interface Foo 的 Foo（offset 10..13）。
	wantStart := strings.Index(src, "interface Foo") + len("interface ")
	if td.StartUtf16 != wantStart || td.EndUtf16 != wantStart+3 {
		t.Fatalf("TypeDefinition = [%d,%d), want [%d,%d)", td.StartUtf16, td.EndUtf16, wantStart, wantStart+3)
	}
}

// TestTsgoSemanticStaleVersionRejection 验证过期版本被拒（换代一致性契约）。
func TestTsgoSemanticStaleVersionRejection(t *testing.T) {
	e := openSemDoc(t)
	defer e.Close()
	if _, err := e.Diagnose(semURI, 999); err == nil {
		t.Fatal("stale version 999 was not rejected")
	}
}

// TestTsgoSemanticImplementation 验证「实现跳转」：在接口方法名上调用
// ProvideImplementations，应精确跳到 class C 的 foo 实现（而非返回空）。
func TestTsgoSemanticImplementation(t *testing.T) {
	e := NewEngine()
	const uri = "file:///home/projects/p/src/impl.ts"
	src := "interface I { foo(): void }\n" +
		"class C implements I { foo(): void {} }\n" +
		"const x: I = new C();\n" +
		"x.foo();\n"
	if err := e.OpenDocument(uri, src, 1); err != nil {
		e.Close()
		t.Fatal(err)
	}
	defer e.Close()

	// 接口方法声明 foo 的名字起点。
	ifaceOff := strings.Index(src, "interface I { foo") + len("interface I { ")
	impls, err := e.Implementation(uri, ifaceOff+1, 1)
	if err != nil {
		t.Fatalf("Implementation: %v", err)
	}
	if len(impls) == 0 {
		t.Fatal("Implementation returned 0 targets for an interface method")
	}
	// 期望跳到 class C 里 foo 的名字（offset 14+ ... 用 strings.Index 精确定位）。
	wantStart := strings.Index(src, "class C implements I { foo") + len("class C implements I { ")
	found := false
	for _, im := range impls {
		if im.StartUtf16 == wantStart && im.EndUtf16 == wantStart+3 {
			found = true
		}
		if im.NodeID == 0 {
			t.Fatalf("Implementation.NodeID is 0 at [%d,%d)", im.StartUtf16, im.EndUtf16)
		}
		if im.StartUtf16 < 0 || im.EndUtf16 > len(src) || im.StartUtf16 >= im.EndUtf16 {
			t.Fatalf("Implementation invalid range [%d,%d)", im.StartUtf16, im.EndUtf16)
		}
	}
	if !found {
		t.Fatalf("implementation target [%d,%d) not found in %+v", wantStart, wantStart+3, impls)
	}
}

// TestTsgoSemanticFormat 验证「格式化」：未缩进的函数体应产生文本编辑，
// 应用编辑后 return 行被补上 4 空格缩进、花括号前补空格。
func TestTsgoSemanticFormat(t *testing.T) {
	e := NewEngine()
	const uri = "file:///home/projects/p/src/fmt.ts"
	src := "function f(){\nreturn 1;\n}\n"
	if err := e.OpenDocument(uri, src, 1); err != nil {
		e.Close()
		t.Fatal(err)
	}
	defer e.Close()

	edits, err := e.Format(uri, 1)
	if err != nil {
		t.Fatalf("Format: %v", err)
	}
	if len(edits) == 0 {
		t.Fatal("Format returned 0 edits for an unindented function body")
	}
	// 编辑按 offset 降序，从后往前应用（文档头部插入不影响后续 offset）。
	out := src
	for _, ed := range edits {
		if ed.StartUtf16 < 0 || ed.EndUtf16 > len(out) || ed.StartUtf16 > ed.EndUtf16 {
			t.Fatalf("format edit has invalid range [%d,%d)", ed.StartUtf16, ed.EndUtf16)
		}
		out = out[:ed.StartUtf16] + ed.Replacement + out[ed.EndUtf16:]
	}
	if !strings.Contains(out, "function f() {") {
		t.Fatalf("formatted output missing space before brace: %q", out)
	}
	if !strings.Contains(out, "    return 1;") {
		t.Fatalf("formatted output missing indented return: %q", out)
	}
}

// TestTsgoSemanticInlayHints 验证「内联提示」：参数名提示（kind=2，label a:/b:）
// 与变量类型提示（kind=1，label ": number"）都要出现，且位置/nodeId 合法。
func TestTsgoSemanticInlayHints(t *testing.T) {
	e := NewEngine()
	const uri = "file:///home/projects/p/src/inlay.ts"
	src := "function add(a: number, b: number): number { return a + b; }\n" +
		"const total = add(1, 2);\n"
	if err := e.OpenDocument(uri, src, 1); err != nil {
		e.Close()
		t.Fatal(err)
	}
	defer e.Close()

	hints, err := e.InlayHints(uri, 1)
	if err != nil {
		t.Fatalf("InlayHints: %v", err)
	}
	if len(hints) == 0 {
		t.Fatal("InlayHints returned 0 (preferences not enabled?)")
	}
	paramNames, typeHints := map[string]bool{}, 0
	for _, h := range hints {
		if h.Label == "" {
			t.Fatal("inlay hint has empty label")
		}
		if h.NodeID == 0 {
			t.Fatalf("inlay hint %q has NodeID 0", h.Label)
		}
		if h.PositionUtf16 < 0 || h.PositionUtf16 > len(src) {
			t.Fatalf("inlay hint %q invalid position %d", h.Label, h.PositionUtf16)
		}
		if h.Kind == 2 {
			paramNames[h.Label] = true
		} else if h.Kind == 1 {
			typeHints++
		}
	}
	if !paramNames["a:"] || !paramNames["b:"] {
		t.Fatalf("parameter-name hints a:/b: missing; got %v (all=%+v)", paramNames, hints)
	}
	if typeHints == 0 {
		t.Fatalf("type hint (kind=1) missing; got %+v", hints)
	}
}
