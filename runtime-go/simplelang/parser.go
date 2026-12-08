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
//	               { pin=3 recoverWhile="recover_property" }
//	private recover_property ::= !(KEY|SEPARATOR|COMMENT)
//
// 全语法穷举对照（docs/11）关键行为：
//   - WHITE_SPACE 未注册为 whitespace token，作为普通 leaf 进入树；
//   - KEY 与非 SEPARATOR 之间的 WS 留在 FILE 根；只有衔接 SEPARATOR/VALUE
//     的 WS 才并入 PROPERTY；
//   - ERROR_ELEMENT 来自 PsiBuilder 的 recoverWhile：当 PROPERTY 内出现
//     BAD_CHARACTER 等非法 token，或根上 BAD_CHARACTER 后紧跟停止集 token
//     时生成（含零长度空 error 节点）。
func parse(src string, toks []Token) *ParseTree {
	root := &Node{Type: EFile, StartUTF16: 0, EndUTF16: utf16Len(src)}

	i := 0
	// everRecovered: 根上是否已通过 BAD_CHARACTER 进入过 recover。PsiBuilder
	// 的 recoverWhile 一旦触发，后续 BAD 不再各自包 ERROR（Token 裸挂）。
	everRecovered := false
	for i < len(toks) {
		t := toks[i]
		switch t.Type {
		case EKey, ESeparator:
			prop, next := parseProperty(toks, i)
			root.Children = append(root.Children, prop)
			i = next
		case EBadCharacter:
			// 连续 BAD：全部裸挂根，由最后一个 BAD 触发 recover 包装。
			root.Children = append(root.Children, leaf(t))
			i++
			lastBadEnd := t.EndUTF16
			for i < len(toks) && toks[i].Type == EBadCharacter {
				root.Children = append(root.Children, leaf(toks[i]))
				lastBadEnd = toks[i].EndUTF16
				i++
			}
			if !everRecovered {
				everRecovered = true
				if i < len(toks) && (toks[i].Type == EKey || toks[i].Type == ESeparator || toks[i].Type == EValue) {
					nxt := toks[i]
					err := &Node{Type: EErrorElem, StartUTF16: nxt.StartUTF16, EndUTF16: nxt.EndUTF16}
					err.Children = append(err.Children, leaf(nxt))
					root.Children = append(root.Children, err)
					i++
				} else if i < len(toks) && toks[i].Type == EComment {
					// BAD 紧接 COMMENT：peek COMMENT 之后（跳过 WS）是否还有
					// KEY/SEP/VALUE。有则零长度 error 推迟为包裹该 token，且
					// 零长度 error 不出现；无则零长度 error 在 COMMENT 之前。
					j := i + 1
					for j < len(toks) && toks[j].Type == EWhitespace {
						j++
					}
					if j < len(toks) && (toks[j].Type == EKey || toks[j].Type == ESeparator || toks[j].Type == EValue) {
						root.Children = append(root.Children, leaf(toks[i])) // COMMENT
						i++
						for i < j {
							root.Children = append(root.Children, leaf(toks[i]))
							i++
						}
						nxt := toks[i]
						err := &Node{Type: EErrorElem, StartUTF16: nxt.StartUTF16, EndUTF16: nxt.EndUTF16}
						err.Children = append(err.Children, leaf(nxt))
						root.Children = append(root.Children, err)
						i++
					} else {
						root.Children = append(root.Children,
							&Node{Type: EErrorElem, StartUTF16: lastBadEnd, EndUTF16: lastBadEnd, Text: ""})
					}
				} else if i >= len(toks) {
					root.Children = append(root.Children,
						&Node{Type: EErrorElem, StartUTF16: lastBadEnd, EndUTF16: lastBadEnd, Text: ""})
				}
			}
			// recover 后续：连续 WS / KEY / SEP / VALUE / COMMENT 裸挂根，
			// 不新起 PROPERTY；遇到下一个 BAD_CHARACTER 才回到本 case。
			for i < len(toks) {
				nt := toks[i].Type
				if nt == EWhitespace || nt == EKey || nt == ESeparator || nt == EValue || nt == EComment {
					root.Children = append(root.Children, leaf(toks[i]))
					i++
				} else {
					break
				}
			}
		case EWhitespace, EComment, EValue:
			root.Children = append(root.Children, leaf(t))
			i++
		}
	}

	fillText(root, src)
	return &ParseTree{Root: root, Src: src}
}

func isStopToken(t ElementType) bool {
	return t == EKey || t == ESeparator || t == EComment
}

// parseProperty 构造一个 PROPERTY。WS 归属：仅衔接 SEPARATOR/VALUE 的 WS
// 并入；PROPERTY 内部的 BAD_CHARACTER 用 ERROR_ELEMENT 包裹并延伸区间。
func parseProperty(toks []Token, idx int) (*Node, int) {
	prop := &Node{Type: EProperty, StartUTF16: toks[idx].StartUTF16}
	i := idx

	// grammar: KEY? SEPARATOR VALUE?
	if i < len(toks) && toks[i].Type == EKey {
		prop.Children = append(prop.Children, leaf(toks[i]))
		i++
		// KEY 后 WS：仅当其后是 SEPARATOR 才并入
		j := i
		for j < len(toks) && toks[j].Type == EWhitespace {
			j++
		}
		if j < len(toks) && toks[j].Type == ESeparator {
			for i < j {
				prop.Children = append(prop.Children, leaf(toks[i]))
				i++
			}
		}
	}
	if i < len(toks) && toks[i].Type == ESeparator {
		prop.Children = append(prop.Children, leaf(toks[i]))
		i++
		// SEPARATOR 后 WS：仅当其后是 VALUE 才并入
		j := i
		for j < len(toks) && toks[j].Type == EWhitespace {
			j++
		}
		if j < len(toks) && toks[j].Type == EValue {
			for i < j {
				prop.Children = append(prop.Children, leaf(toks[i]))
				i++
			}
			prop.Children = append(prop.Children, leaf(toks[i]))
			i++
		}
	}

	// PROPERTY 内紧随的 BAD_CHARACTER（可带前导 WS）：用 ERROR_ELEMENT 包裹，
	// PROPERTY 延伸覆盖。典型 "k\x" / "k \x"。
	{
		j := i
		for j < len(toks) && toks[j].Type == EWhitespace {
			j++
		}
		if j < len(toks) && toks[j].Type == EBadCharacter {
			for i < j {
				prop.Children = append(prop.Children, leaf(toks[i]))
				i++
			}
			bad := toks[i]
			err := &Node{Type: EErrorElem, StartUTF16: bad.StartUTF16, EndUTF16: bad.EndUTF16}
			err.Children = append(err.Children, leaf(bad))
			prop.Children = append(prop.Children, err)
			i++
			// 紧随的额外 BAD_CHARACTER 裸挂进同一 PROPERTY（不再包 ERROR），
			// 典型 "a\\b"：PROPERTY("a\") 后第二个 "\" 裸挂，b 另起 PROPERTY。
			for i < len(toks) && toks[i].Type == EBadCharacter {
				prop.Children = append(prop.Children, leaf(toks[i]))
				i++
			}
		}
	}

	prop.EndUTF16 = prop.StartUTF16
	if len(prop.Children) > 0 {
		last := prop.Children[len(prop.Children)-1]
		prop.EndUTF16 = last.EndUTF16
	}
	return prop, i
}

func leaf(t Token) *Node {
	return &Node{Type: t.Type, StartUTF16: t.StartUTF16, EndUTF16: t.EndUTF16, Text: t.Text}
}

// fillText 递归为每个节点补 Text。IDEA ASTNode.getText() 返回该节点区间内
// 的完整文本（含区间内空白）；由于 children 覆盖了区间内所有 token，拼接
// children 文本即为区间文本（O(n)）。
func fillText(n *Node, src string) {
	// 后序：先填子节点，父节点拼接时子 Text 才就绪。
	for _, c := range n.Children {
		fillText(c, src)
	}
	if n.Type == EFile {
		n.Text = src
	} else if len(n.Children) > 0 {
		var b []byte
		for _, c := range n.Children {
			b = append(b, c.Text...)
		}
		n.Text = string(b)
	}
}

// Parse 解析源码返回语法树。
func Parse(src string) *ParseTree { return parse(src, lex(src)) }

// DumpSEXpr 导出规范化 S 表达式，用于与 IDEA 侧 dump 逐节点文本比对。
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
