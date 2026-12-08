// Command emitbuild_toml 把 Go 侧 toml 包的解析结果导出为 AST 构建协议，
// 格式与 emitbuild（Simple）一致：SRC / TOK / EVT。
//
// 用途：研究分支 research/pk-builder-native-ast 的 TOML 语义生态验证 ——
// Go 负责词法+语法，Java 侧用官方 TOML elementType 构建原生 AST，
// 并复用官方/自建语义扩展点。协议中 elementType 用官方 TomlElementTypes 的
// toString 名称（与全语法穷举 parity 一致）。
package main

import (
	"encoding/base64"
	"fmt"
	"os"
	"strings"

	"remote-psi/runtime-go/toml"
)

// 叶子 token（PsiBuilder 中作为 leaf）；WHITE_SPACE/COMMENT 由 builder 隐式跳过，
// 不对它们显式 ADV。复合节点（KEY/KEY_VALUE/TABLE/...）用 START/END。
func isTokenType(t toml.ElementType) bool {
	switch t {
	case toml.EBareKey, toml.EBareKeyOrNumber, toml.EBareKeyOrBoolean, toml.EBareKeyOrDate,
		toml.EBasicString, toml.ELiteralString, toml.EMultiBasicString, toml.EMultiLiteralStr,
		toml.ENumber, toml.EBoolean, toml.EDateTime,
		toml.EEq, toml.ELBrack, toml.ERBrack, toml.ELCurly, toml.ERCurly, toml.EComma,
		toml.EBadCharacter:
		return true
	}
	return false
}

func isSkipped(t toml.ElementType) bool {
	return t == toml.EWhitespace || t == toml.EComment
}

func emitEvents(n *toml.Node) {
	if len(n.Children) == 0 {
		if isSkipped(n.Type) {
			return
		}
		if isTokenType(n.Type) {
			fmt.Printf("EVT\tADV\t%s\t%d\t%d\n", n.Type, n.StartUTF16, n.EndUTF16)
			return
		}
	}
	fmt.Printf("EVT\tSTART\t%s\t%d\t%d\n", n.Type, n.StartUTF16, n.EndUTF16)
	for _, c := range n.Children {
		emitEvents(c)
	}
	fmt.Printf("EVT\tEND\t%s\t%d\t%d\n", n.Type, n.StartUTF16, n.EndUTF16)
}

func emitOne(src string) {
	tree := toml.Parse(src)
	fmt.Printf("SRC\t%s\n", base64.StdEncoding.EncodeToString([]byte(src)))
	for i, t := range toml.Lex(src) {
		fmt.Printf("TOK\t%d\t%s\t%d\t%d\n", i, t.Type, t.StartUTF16, t.EndUTF16)
	}
	emitEvents(tree.Root)
}

func main() {
	if len(os.Args) == 3 && os.Args[1] == "--batch" {
		data, err := os.ReadFile(os.Args[2])
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		n := 0
		for _, line := range strings.Split(string(data), "\n") {
			line = strings.TrimSpace(line)
			if line == "" {
				continue
			}
			raw, err := base64.StdEncoding.DecodeString(line)
			if err != nil {
				fmt.Fprintln(os.Stderr, err)
				os.Exit(1)
			}
			fmt.Printf("BEGIN\t%d\n", n)
			emitOne(string(raw))
			fmt.Printf("END\t%d\n", n)
			n++
		}
		return
	}
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "usage: emitbuild_toml <source-text> | emitbuild_toml --batch <base64-list>")
		os.Exit(2)
	}
	emitOne(os.Args[1])
}
