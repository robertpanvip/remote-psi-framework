package toml

// Node 是与 IDEA ASTNode 树逐节点可比的一棵树节点。
type Node struct {
	Type       ElementType
	StartUTF16 int
	EndUTF16   int
	Text       string
	Children   []*Node
}

type ParseTree struct {
	Root *Node
	Src  string
}

// parser 按官方 TOML.bnf 的 PsiBuilder 行为构造树。关键 remap（对照发现）：
//   - KEY 位置：BARE_KEY_OR_NUMBER / BARE_KEY_OR_BOOLEAN → BARE_KEY；
//   - LITERAL 位置：BARE_KEY_OR_NUMBER → NUMBER，BARE_KEY_OR_BOOLEAN → BOOLEAN。
// 双关 token 在 token dump 中保留原始类型，只在 PSI 树中 remap，这正是官方行为。
type parser struct {
	toks []Token
	pos  int
	src  string
}

func (p *parser) cur() *Token {
	if p.pos < len(p.toks) { return &p.toks[p.pos] }
	return nil
}
func (p *parser) at(t ElementType) bool {
	c := p.cur()
	return c != nil && c.Type == t
}
func (p *parser) advance() *Token {
	t := &p.toks[p.pos]
	p.pos++
	return t
}

// isValueToken 判定一个 token 能否作为 LITERAL 的内容。
func isValueToken(t ElementType) bool {
	switch t {
	case EBareKey, EBareKeyOrNumber, EBareKeyOrBoolean,
		EBasicString, ELiteralString, EMultiBasicString, EMultiLiteralStr,
		ENumber, EBoolean, EDateTime:
		return true
	}
	return false
}

// remapLiteral 把双关 token 映射到 LITERAL 内的 elementType。
func remapLiteral(t ElementType) ElementType {
	switch t {
	case EBareKeyOrNumber: return ENumber
	case EBareKeyOrBoolean: return EBoolean
	}
	return t
}

func leafOf(t *Token, typ ElementType) *Node {
	return &Node{Type: typ, StartUTF16: t.StartUTF16, EndUTF16: t.EndUTF16, Text: t.Text}
}

// parseKey 解析 KEY ::= KEY_SEGMENT ('.' KEY_SEGMENT)*；KEY_SEGMENT 包裹一个 BARE_KEY。
func (p *parser) parseKey() *Node {
	key := &Node{Type: EKey}
	if p.pos >= len(p.toks) { return key }
	start := p.toks[p.pos].StartUTF16
	key.StartUTF16 = start
	for {
		seg := &Node{Type: EKeySegment}
		t := p.cur()
		if t == nil { break }
		seg.StartUTF16 = t.StartUTF16
		// KEY_SEGMENT 也接受 BARE_KEY_OR_NUMBER / BARE_KEY_OR_BOOLEAN / NUMBER
		if isKeySegmentToken(t.Type) {
			seg.Children = append(seg.Children, leafOf(p.advance(), EBareKey))
			seg.EndUTF16 = seg.Children[0].EndUTF16
			key.Children = append(key.Children, seg)
		} else {
			break
		}
		if p.at(EDot) {
			key.Children = append(key.Children, leafOf(p.advance(), EDot))
			continue
		}
		break
	}
	if len(key.Children) > 0 {
		last := key.Children[len(key.Children)-1]
		key.EndUTF16 = last.EndUTF16
	}
	return key
}

func isKeySegmentToken(t ElementType) bool {
	return t == EBareKey || t == EBareKeyOrNumber || t == EBareKeyOrBoolean || t == ENumber
}

// parseLiteral 解析 LITERAL ::= 标量 token（值位置）。
func (p *parser) parseLiteral() *Node {
	t := p.advance()
	lit := &Node{Type: ELiteral, StartUTF16: t.StartUTF16, EndUTF16: t.EndUTF16}
	lit.Children = append(lit.Children, leafOf(t, remapLiteral(t.Type)))
	return lit
}

// parseKeyValue 解析 KEY_VALUE ::= KEY WS '=' WS LITERAL。入口 token 为 KEY 起始。
func (p *parser) parseKeyValue() *Node {
	kv := &Node{Type: EKeyValue}
	first := p.advance()
	kv.StartUTF16 = first.StartUTF16
	// 构造 KEY（first 已消费，需回退一位复用 parseKey）
	p.pos--
	key := p.parseKey()
	kv.Children = append(kv.Children, key)
	// WS before '='
	for p.at(EWhitespace) { kv.Children = append(kv.Children, leafOf(p.advance(), EWhitespace)) }
	if p.at(EEq) { kv.Children = append(kv.Children, leafOf(p.advance(), EEq)) }
	for p.at(EWhitespace) { kv.Children = append(kv.Children, leafOf(p.advance(), EWhitespace)) }
	if p.cur() != nil {
		switch p.cur().Type {
		case ELCurly:
			// INLINE_TABLE 直接作为 KEY_VALUE 子节点（官方无 LITERAL 包裹）
			kv.Children = append(kv.Children, p.parseInlineTable())
		case ELBrack:
			// ARRAY 直接作为 KEY_VALUE 子节点
			kv.Children = append(kv.Children, p.parseArray())
		default:
			if isValueToken(p.cur().Type) {
				kv.Children = append(kv.Children, p.parseLiteral())
			}
		}
	}
	kv.EndUTF16 = kv.StartUTF16
	if len(kv.Children) > 0 {
		last := kv.Children[len(kv.Children)-1]
		kv.EndUTF16 = last.EndUTF16
	}
	return kv
}

// parseTableHeader 解析 TABLE_HEADER ::= '[' KEY ']' | '[[' KEY ']]'。
func (p *parser) parseTableHeader() *Node {
	th := &Node{Type: ETableHeader}
	open := p.advance() // '['
	th.StartUTF16 = open.StartUTF16
	th.Children = append(th.Children, leafOf(open, ELBrack))
	// '[['
	if p.at(ELBrack) {
		th.Children = append(th.Children, leafOf(p.advance(), ELBrack))
	}
	for p.at(EWhitespace) { th.Children = append(th.Children, leafOf(p.advance(), EWhitespace)) }
	th.Children = append(th.Children, p.parseKey())
	for p.at(EWhitespace) { th.Children = append(th.Children, leafOf(p.advance(), EWhitespace)) }
	if p.at(ERBrack) { th.Children = append(th.Children, leafOf(p.advance(), ERBrack)) }
	if p.at(ERBrack) { th.Children = append(th.Children, leafOf(p.advance(), ERBrack)) }
	th.EndUTF16 = th.Children[len(th.Children)-1].EndUTF16
	return th
}

// parseInlineTable 解析 INLINE_TABLE ::= '{' (KEY_VALUE (',' KEY_VALUE)*)? '}'。
func (p *parser) parseInlineTable() *Node {
	it := &Node{Type: EInlineTable}
	open := p.advance()
	it.StartUTF16 = open.StartUTF16
	it.Children = append(it.Children, leafOf(open, ELCurly))
	for p.pos < len(p.toks) {
		if p.at(ERCurly) { it.Children = append(it.Children, leafOf(p.advance(), ERCurly)); break }
		if p.at(EWhitespace) { it.Children = append(it.Children, leafOf(p.advance(), EWhitespace)); continue }
		if p.at(EComma) { it.Children = append(it.Children, leafOf(p.advance(), EComma)); continue }
		if isKeyStart(p.cur().Type) {
			it.Children = append(it.Children, p.parseKeyValue())
			continue
		}
		// 异常 token：作为 leaf 保留避免死循环
		badType := p.cur().Type
		it.Children = append(it.Children, leafOf(p.advance(), badType))
	}
	it.EndUTF16 = it.Children[len(it.Children)-1].EndUTF16
	return it
}

// parseArray 解析 ARRAY ::= '[' (LITERAL (',' LITERAL)*)? ']'。
func (p *parser) parseArray() *Node {
	arr := &Node{Type: EArray}
	open := p.advance()
	arr.StartUTF16 = open.StartUTF16
	arr.Children = append(arr.Children, leafOf(open, ELBrack))
	for p.pos < len(p.toks) {
		if p.at(ERBrack) { arr.Children = append(arr.Children, leafOf(p.advance(), ERBrack)); break }
		if p.at(EWhitespace) { arr.Children = append(arr.Children, leafOf(p.advance(), EWhitespace)); continue }
		if p.at(EComma) { arr.Children = append(arr.Children, leafOf(p.advance(), EComma)); continue }
		if p.cur() != nil && isValueToken(p.cur().Type) {
			arr.Children = append(arr.Children, p.parseLiteral())
			continue
		}
		badType := p.cur().Type
		arr.Children = append(arr.Children, leafOf(p.advance(), badType))
	}
	arr.EndUTF16 = arr.Children[len(arr.Children)-1].EndUTF16
	return arr
}

func isKeyStart(t ElementType) bool {
	return t == EBareKey || t == EBareKeyOrNumber || t == EBareKeyOrBoolean || t == ENumber ||
		t == EBasicString || t == ELiteralString
}

// parse 构造完整 TOML 文件树。
//
// 官方 PsiBuilder 的顶层行为（对照 dump 反推）：
//   - KEY_VALUE 直接挂 FILE；
//   - TABLE / ARRAY_TABLE 从 TABLE_HEADER 开始，吞掉其后到下一个 TABLE/ARRAY_TABLE
//     之前的 WS / KEY_VALUE / COMMENT（含结尾前的换行 WS 归下一段的 root 或 table）；
//   - 独立的 WHITE_SPACE / COMMENT 挂 FILE；
//   - 错误恢复：连续 BAD_CHARACTER，第一个被包进 ERROR_ELEMENT，其余裸挂 FILE；
//     若随后出现 '='，其后的标量裸挂 FILE（不包 LITERAL）。
func parse(src string, toks []Token) *ParseTree {
	root := &Node{Type: EFile, StartUTF16: 0, EndUTF16: utf16Len(src)}
	p := &parser{toks: toks, src: src}

	for p.pos < len(p.toks) {
		t := p.cur()
		switch t.Type {
		case EWhitespace, EComment:
			root.Children = append(root.Children, leafOf(p.advance(), t.Type))
		case ELBrack:
			// table header —— 可能是 TABLE 或 ARRAY_TABLE
			th := p.parseTableHeader()
			isArray := len(th.Children) >= 2 && th.Children[1].Type == ELBrack
			container := &Node{Type: ETable}
			if isArray { container.Type = EArrayTable }
			container.StartUTF16 = th.StartUTF16
			container.Children = append(container.Children, th)
			// 吞掉 body：WS / KEY_VALUE / COMMENT，直到下一个 '[' 或 EOF。
			// 官方 grammar 的 NewLineKeyValue = NewLine KeyValue：换行 WS 只在
			// 其后紧跟 KEY_VALUE 时才属于 TABLE；尾随在末尾/下一表头前的 WS
			// 留在 FILE 层（对照 case 3 的 ARRAY_TABLE 结尾换行即挂 FILE）。
			for p.pos < len(p.toks) {
				ct := p.cur().Type
				if ct == ELBrack { break }
				if ct == EWhitespace || ct == EComment {
					// 向前看：跳过连续 WS/COMMENT，若后面是 KEY 起点则消费，否则留给 FILE
					look := p.pos
					for look < len(p.toks) && (p.toks[look].Type == EWhitespace || p.toks[look].Type == EComment) {
						look++
					}
					if look < len(p.toks) && isKeyStart(p.toks[look].Type) {
						container.Children = append(container.Children, leafOf(p.advance(), ct))
					} else {
						break
					}
				} else if isKeyStart(ct) {
					container.Children = append(container.Children, p.parseKeyValue())
				} else {
					break
				}
			}
			container.EndUTF16 = container.StartUTF16
			if len(container.Children) > 0 {
				container.EndUTF16 = container.Children[len(container.Children)-1].EndUTF16
			}
			root.Children = append(root.Children, container)
		case EBadCharacter:
			// 第一个 BAD_CHARACTER 包进 ERROR_ELEMENT
			err := &Node{Type: EErrorElem}
			bad := p.advance()
			err.StartUTF16, err.EndUTF16 = bad.StartUTF16, bad.EndUTF16
			err.Children = append(err.Children, leafOf(bad, EBadCharacter))
			root.Children = append(root.Children, err)
			// 连续 BAD_CHARACTER 裸挂
			for p.at(EBadCharacter) {
				root.Children = append(root.Children, leafOf(p.advance(), EBadCharacter))
			}
		case EEq:
			// 错误恢复中出现的 '='：裸挂；随后 WS 与标量也裸挂（不构造 KEY_VALUE）
			root.Children = append(root.Children, leafOf(p.advance(), EEq))
			for p.pos < len(p.toks) {
				vt := p.cur().Type
				if vt == EWhitespace || isValueToken(vt) {
					root.Children = append(root.Children, leafOf(p.advance(), remapLiteral(vt)))
				} else {
					break
				}
			}
		default:
			if isKeyStart(t.Type) {
				root.Children = append(root.Children, p.parseKeyValue())
			} else if isValueToken(t.Type) {
				// 裸标量（错误恢复），remap 后裸挂
				vt := p.cur().Type
				root.Children = append(root.Children, leafOf(p.advance(), remapLiteral(vt)))
			} else {
				root.Children = append(root.Children, leafOf(p.advance(), t.Type))
			}
		}
	}

	fillText(root, src, buildU16ByteMap(src))
	return &ParseTree{Root: root, Src: src}
}

// buildU16ByteMap 预计算 UTF-16 code unit 偏移 → UTF-8 字节偏移的映射。
// 一次 O(n) 构建，供每个节点 O(1) 取区间——避免逐节点从源串开头重扫的 O(n²)。
func buildU16ByteMap(s string) []int {
	m := make([]int, 0, len(s)+1)
	m = append(m, 0) // UTF-16 偏移 0 → 字节 0
	for i := 0; i < len(s); {
		_, size := decodeRune(s, i)
		i += size
		if size >= 4 {
			m = append(m, i, i) // 辅助平面占 2 个 code unit，映射到同一字节边界
		} else {
			m = append(m, i)
		}
	}
	return m
}

// fillText 用源串区间给每个节点补 Text。IDEA ASTNode.getText() 返回节点
// [start,end) 区间的完整文本（含区间内所有 token），直接按 UTF-16 偏移切片。
func fillText(n *Node, src string, byteMap []int) {
	b0, b1 := 0, len(src)
	if n.StartUTF16 < len(byteMap) { b0 = byteMap[n.StartUTF16] }
	if n.EndUTF16 < len(byteMap) { b1 = byteMap[n.EndUTF16] }
	if b1 < b0 { b1 = b0 }
	n.Text = src[b0:b1]
	for _, c := range n.Children { fillText(c, src, byteMap) }
}

// Parse 解析源码返回语法树（FILE 根 Text = 完整源串）。
func Parse(src string) *ParseTree {
	tree := parse(src, lex(src))
	tree.Root.Text = src
	return tree
}

// DumpSEXpr 导出与 IDEA 侧同格式的 S 表达式，逐字节比对。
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
	if n == 0 { return "0" }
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
		case '"': b = append(b, '\\', '"')
		case '\\': b = append(b, '\\', '\\')
		case '\n': b = append(b, '\\', 'n')
		case '\r': b = append(b, '\\', 'r')
		case '\t': b = append(b, '\\', 't')
		default:
			if c < 0x20 { b = append(b, '\\', 'x', hex[c>>4], hex[c&0xf]) } else { b = append(b, c) }
		}
	}
	b = append(b, '"')
	return string(b)
}
