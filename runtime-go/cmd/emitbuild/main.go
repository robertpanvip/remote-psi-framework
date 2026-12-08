// Command emitbuild 把 Go 侧 simplelang 的解析结果导出为「AST 构建协议」。
//
// 这是研究分支 research/pk-builder-native-ast 的最小 PoC 组件：
// Go 负责词法 + 语法分析，输出 token 流与语法事件；Java/Kotlin 侧消费这些
// 事件并调用 IntelliJ PsiBuilder，构建真正的 IntelliJ 原生 ASTNode/PSI。
//
// 输出为面向调试的文本协议（每行一条，字段用 TAB 分隔）：
//
//	SRC\t<base64(UTF-8 source)>
//	TOK\t<index>\t<elementType>\t<startUTF16>\t<endUTF16>
//	EVT\tSTART|ADV|END\t<elementType>\t<startUTF16>\t<endUTF16>
//
// START/END 对应 PsiBuilder.mark()/marker.done(type)；ADV 对应
// builder.advanceLexer()。零长度 ERROR_ELEMENT 也输出 START/END，
// 因为它是 PsiBuilder 生成的空复合节点，不消耗任何 token。
package main

import (
	"encoding/base64"
	"fmt"
	"os"
	"strings"

	"remote-psi/runtime-go/simplelang"
)

func isTokenType(t simplelang.ElementType) bool {
	switch t {
	case simplelang.EComment, simplelang.ECRLF, simplelang.EKey,
		simplelang.ESeparator, simplelang.EValue,
		simplelang.EWhitespace, simplelang.EBadCharacter:
		return true
	}
	return false
}

func emitEvents(n *simplelang.Node) {
	if len(n.Children) == 0 {
		// PsiBuilderImpl.advanceLexer() 会自动跳过 WHITE_SPACE 和 COMMENT
		// （后者由 ParserDefinition.getCommentTokens 注册），并把它们作为 leaf
		// 插入当前 marker。因此 Go 事件流不能对这两类显式 ADV，否则 Java 侧
		// token 指针对齐错位（被重复消费）。
		if n.Type == simplelang.EWhitespace || n.Type == simplelang.EComment {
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
	tree := simplelang.Parse(src)
	fmt.Printf("SRC\t%s\n", base64.StdEncoding.EncodeToString([]byte(src)))
	for i, t := range simplelang.Lex(src) {
		fmt.Printf("TOK\t%d\t%s\t%d\t%d\n", i, t.Type, t.StartUTF16, t.EndUTF16)
	}
	emitEvents(tree.Root)
}

func main() {
	if len(os.Args) == 3 && os.Args[1] == "--batch" {
		// 每行一条 Base64(UTF-8) 源码，逐条输出构建协议，用 BEGIN/END 分隔。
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
		fmt.Fprintln(os.Stderr, "usage: emitbuild <source-text> | emitbuild --batch <base64-list>")
		os.Exit(2)
	}
	emitOne(os.Args[1])
}
