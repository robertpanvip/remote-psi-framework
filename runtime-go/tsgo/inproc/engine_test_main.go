//go:build tsgo_inproc
// +build tsgo_inproc

// 本文件在拷入 fork 后作为 cmd/rpsi-bridge/main.go 使用（构建脚本会重命名）。
// 它验证 Engine 的自定义契约函数：打开一个 TS 文档，逐项调用 6 大语义并打印结果。
package main

import (
	"fmt"
	"os"

	"remote-psi/runtime-go/tsgo/inproc"
)

func main() {
	const uri = "file:///home/projects/p/src/index.ts"
	const content = "function add(a: number, b: number): number { return a + b; }\n" +
		"const wrong: string = add(1, 2);\n" +
		"unknownFunc(wrong);\n" +
		"console.log(wrong);\n" +
		"wrong.\n"

	e := inproc.NewEngine()
	defer e.Close()
	if err := e.OpenDocument(uri, content, 1); err != nil {
		fmt.Fprintf(os.Stderr, "[ERR] open: %v\n", err)
		os.Exit(1)
	}

	ok := 0
	pass := func(name string, err error, detail string) {
		if err != nil {
			fmt.Fprintf(os.Stderr, "[FAIL] %s: %v\n", name, err)
			os.Exit(1)
		}
		fmt.Printf("[OK] %s: %s\n", name, detail)
		ok++
	}

	diags, err := e.Diagnose(uri, 1)
	pass("Diagnose", err, fmt.Sprintf("%d diagnostic(s)", len(diags)))
	for _, d := range diags {
		fmt.Printf("     TS%s @%d-%d: %s\n", d.Code, d.StartUtf16, d.EndUtf16, d.Message)
	}

	// add(1,2) 里的 add：定位到第 2 行 "const wrong: string = add(...)" 中 add 的起点。
	const addOff = len("function add(a: number, b: number): number { return a + b; }\nconst wrong: string = ")
	def, err := e.Definition(uri, addOff+1, 1)
	pass("Definition", err, fmt.Sprintf("nodeId=%d @%d", nodeOf(def), offOf(def)))

	refs, err := e.References(uri, len("function add(a: number, b: number): number { return a + b; }\nconst ")+1, 1, true)
	pass("References", err, fmt.Sprintf("%d ref(s)", len(refs)))

	edits, err := e.Rename(uri, len("function add(a: number, b: number): number { return a + b; }\nconst ")+1, "correct", 1)
	pass("Rename", err, fmt.Sprintf("%d edit(s)", len(edits)))

	comps, err := e.Complete(uri, len(content), 1)
	pass("Complete", err, fmt.Sprintf("%d item(s)", len(comps)))

	tokens, err := e.SemanticTokens(uri, 1)
	pass("SemanticTokens", err, fmt.Sprintf("%d token(s)", len(tokens)))
	if len(tokens) == 0 {
		fmt.Fprintln(os.Stderr, "[FAIL] SemanticTokens returned 0; PSI parity requires real highlight tokens")
		os.Exit(1)
	}
	for _, t := range tokens[:min(8, len(tokens))] {
		fmt.Printf("     role=%d %q @%d-%d\n", t.Role, t.Name, t.StartUtf16, t.EndUtf16)
	}

	// 版本校验：过期版本必须被拒绝
	_, err = e.Diagnose(uri, 999)
	if err == nil {
		fmt.Fprintln(os.Stderr, "[FAIL] stale version was not rejected")
		os.Exit(1)
	}
	fmt.Println("[OK] stale-version rejection")
	ok++

	fmt.Printf("=== 自定义契约引擎：%d 项通过（进程内，无 LSP 子进程/stdio） ===\n", ok)
}

func nodeOf(d *inproc.DefinitionOut) uint64 {
	if d == nil {
		return 0
	}
	return d.NodeID
}
func offOf(d *inproc.DefinitionOut) int {
	if d == nil {
		return -1
	}
	return d.StartUtf16
}
