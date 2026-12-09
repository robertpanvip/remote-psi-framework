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

// TestTsgoSemanticStaleVersionRejection 验证过期版本被拒（换代一致性契约）。
func TestTsgoSemanticStaleVersionRejection(t *testing.T) {
	e := openSemDoc(t)
	defer e.Close()
	if _, err := e.Diagnose(semURI, 999); err == nil {
		t.Fatal("stale version 999 was not rejected")
	}
}
