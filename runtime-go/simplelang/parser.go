package simplelang

// Node 是移植版 PSI 树的一个节点。层级结构、elementType、UTF-16 偏移与
// 文本均设计成与 IDEA 原生 PSI dump 出的树逐节点可比。
type Node struct {
	Type       ElementType
	StartUTF16 int
	EndUTF16   int
	Text       string
	Children   []*Node
}

// ParseTree 是一次完整解析的结果。
type ParseTree struct {
	Root *Node // SIMPLE_FILE，Start=0, End=源码 UTF-16 长度
	Src  string
}

// parse 按官方 Simple.bnf 把 token 流构造成树：
//
//	simpleFile ::= item_*
//	private item_ ::= (property | COMMENT | CRLF)
//	property   ::= (KEY? SEPARATOR VALUE?) | KEY
//
// 与 IDEA 原生 PSI 对照后的关键校正（docs/11 记录）：
//   - 官方 SimpleParserDefinition 未重写 getWhitespaceTokens()，WHITE_SPACE
//     不在 PsiBuilder 的 whitespace 集合里，因此作为普通 leaf 节点进入 PSI 树。
//   - grammar 的 CRLF 分支是死代码（lexer 从不产生 CRLF token），换行归 WHITE_SPACE。
//   - PROPERTY 区间覆盖 KEY 起、VALUE 止；区间内的 WHITE_SPACE 也属其 children。
func parse(src string, toks []Token) *ParseTree {
	root := &Node{Type: EFile, StartUTF16: 0, EndUTF16: utf16Len(src)}

	i := 0
	for i < len(toks) {
		t := toks[i]
		switch t.Type {
		case EKey, ESeparator:
			// property ::= (KEY? SEPARATOR VALUE?) | KEY
			prop := &Node{Type: EProperty}
			// KEY?
			if toks[i].Type == EKey {
				prop.Children = append(prop.Children, leaf(toks[i]))
				prop.StartUTF16 = toks[i].StartUTF16
				i++
				// KEY 与 SEPARATOR 之间的 WHITE_SPACE 留在 PROPERTY 内
				for i < len(toks) && toks[i].Type == EWhitespace {
					prop.Children = append(prop.Children, leaf(toks[i]))
					i++
				}
			} else {
				prop.StartUTF16 = toks[i].StartUTF16
			}
			// SEPARATOR
			if i < len(toks) && toks[i].Type == ESeparator {
				prop.Children = append(prop.Children, leaf(toks[i]))
				i++
				// SEPARATOR 与 VALUE 之间的 WHITE_SPACE 留在 PROPERTY 内
				for i < len(toks) && toks[i].Type == EWhitespace {
					prop.Children = append(prop.Children, leaf(toks[i]))
					i++
				}
				// VALUE?
				if i < len(toks) && toks[i].Type == EValue {
					prop.Children = append(prop.Children, leaf(toks[i]))
					i++
				}
			}
			prop.EndUTF16 = prop.StartUTF16
			if len(prop.Children) > 0 {
				last := prop.Children[len(prop.Children)-1]
				prop.EndUTF16 = last.EndUTF16
			}
			root.Children = append(root.Children, prop)
		case EWhitespace, EComment:
			// 不在 PROPERTY 内的 WHITE_SPACE / COMMENT 直接挂在根上。
			root.Children = append(root.Children, leaf(t))
			i++
		case EBadCharacter, EValue:
			// 平台 error token / 无引导的 VALUE：PsiBuilder 仍会作为 leaf 保留。
			root.Children = append(root.Children, leaf(t))
			i++
		}
	}

	fillText(root, src)
	return &ParseTree{Root: root, Src: src}
}

func leaf(t Token) *Node {
	return &Node{Type: t.Type, StartUTF16: t.StartUTF16, EndUTF16: t.EndUTF16, Text: t.Text}
}

// fillText 递归为每个节点补 Text。IDEA ASTNode.getText() 返回该节点区间内
// 的完整文本（含区间内空白）。由于 children 已覆盖区间内所有 token（含
// WHITE_SPACE），拼接 children 的文本即为区间文本——O(n) 而非逐节点从源串
// 扫描的 O(n²)。FILE 根节点的 Text 是完整源串。
func fillText(n *Node, src string) {
	if n.Type == EFile {
		n.Text = src
	} else if len(n.Children) > 0 {
		var b []byte
		for _, c := range n.Children {
			b = append(b, c.Text...)
		}
		n.Text = string(b)
	}
	for _, c := range n.Children {
		fillText(c, src)
	}
}

// Parse 解析源码返回语法树。
func Parse(src string) *ParseTree { return parse(src, lex(src)) }

// DumpSEXpr 导出规范化 S 表达式，用于与 IDEA 侧 dump 逐节点文本比对。
// 格式： (TYPE [start,end) text)  子树缩进递归。
func (t *ParseTree) DumpSEXpr() string {
	var b []byte
	dumpNode(t.Root, &b)
	return string(b)
}

func dumpNode(n *Node, b *[]byte) {
	*b = append(*b, '(')
	*b = append(*b, string(n.Type)...)
	*b = append(*b, ' ')
	*b = append(*b, '[')
	*b = append(*b, itoa(n.StartUTF16)...)
	*b = append(*b, ',')
	*b = append(*b, itoa(n.EndUTF16)...)
	*b = append(*b, ')')
	*b = append(*b, ' ')
	*b = append(*b, quote(n.Text)...)
	for _, c := range n.Children {
		*b = append(*b, ' ')
		dumpNode(c, b)
	}
	*b = append(*b, ')')
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var buf [20]byte
	i := len(buf)
	for n > 0 {
		i--
		buf[i] = byte('0' + n%10)
		n /= 10
	}
	return string(buf[i:])
}

func quote(s string) string {
	const hex = "0123456789abcdef"
	var b []byte
	b = append(b, '"')
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch c {
		case '"':
			b = append(b, '\\', '"')
		case '\\':
			b = append(b, '\\', '\\')
		case '\n':
			b = append(b, '\\', 'n')
		case '\r':
			b = append(b, '\\', 'r')
		case '\t':
			b = append(b, '\\', 't')
		default:
			if c < 0x20 {
				b = append(b, '\\', 'x', hex[c>>4], hex[c&0xf])
			} else {
				b = append(b, c)
			}
		}
	}
	b = append(b, '"')
	return string(b)
}
