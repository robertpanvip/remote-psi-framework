package json

import "strings"

// Node 是 ASTNode/PSI 树的一个节点。偏移同时提供 UTF-16（dump 对齐）与字节（snapshot）。
type Node struct {
	Type      ElementType
	StartU16  int
	EndU16    int
	StartByte int
	EndByte   int
	Text      string
	Children  []*Node
	// Leaf=true 表示这是一个 token 叶子（无子节点），offset 直接来自 token。
	Leaf bool
}

type ParseTree struct {
	Root *Node
	Src  string
}

// parser 用 token 序列递归下降建树。
type parser struct {
	toks []Token
	pos  int
	src  string
}

func (p *parser) peek() *Token {
	if p.pos < len(p.toks) {
		return &p.toks[p.pos]
	}
	return nil
}

func (p *parser) at(typ ElementType) bool {
	t := p.peek()
	return t != nil && t.Type == typ
}

// leaf 把一个 token 变成叶子节点。
func leaf(t *Token) *Node {
	return &Node{Type: t.Type, StartU16: t.StartU16, EndU16: t.EndU16,
		StartByte: t.StartByte, EndByte: t.EndByte, Text: t.Text, Leaf: true}
}

// composite 建复合节点，区间在 finish 时按子节点收缩。
func composite(typ ElementType) *Node {
	return &Node{Type: typ, StartU16: -1, StartByte: -1}
}

// finish 用首尾子节点确定复合节点区间与文本。
func finish(n *Node, src string) {
	if n.StartU16 < 0 {
		// 空复合节点，区间退回 0
		n.StartU16, n.EndU16 = 0, 0
		n.StartByte, n.EndByte = 0, 0
		n.Text = ""
		return
	}
	first, last := n.Children[0], n.Children[len(n.Children)-1]
	n.StartU16, n.EndU16 = first.StartU16, last.EndU16
	n.StartByte, n.EndByte = first.StartByte, last.EndByte
	n.Text = src[n.StartByte:n.EndByte]
}

// add 挂子节点并维护区间。
func add(n, c *Node) {
	n.Children = append(n.Children, c)
	if n.StartU16 < 0 {
		n.StartU16, n.StartByte = c.StartU16, c.StartByte
	}
	n.EndU16, n.EndByte = c.EndU16, c.EndByte
}

// skipTrivia 把连续的白空格/comment token 作为叶子挂到父节点（官方行为：这些 token
// 不被 parser 消费，直接出现在 AST 中）。
func (p *parser) skipTrivia(parent *Node) {
	for {
		t := p.peek()
		if t == nil {
			return
		}
		if t.Type == EWhitespace || t.Type == ELineComment || t.Type == EBlockComment {
			add(parent, leaf(t))
			p.pos++
			continue
		}
		return
	}
}

// wrap 建一个包装复合节点（STRING_LITERAL 等），消费一个 token 叶子。
func (p *parser) wrap(typ ElementType) *Node {
	n := composite(typ)
	t := p.peek()
	add(n, leaf(t))
	p.pos++
	finish(n, p.src)
	return n
}

// Parse 对 JSON 源码建树，返回 FILE 根。
func Parse(src string) *ParseTree {
	p := &parser{toks: lex(src), src: src}
	root := composite(EFile)
	for p.peek() != nil {
		p.parseValueInto(root)
	}
	finish(root, src)
	return &ParseTree{Root: root, Src: src}
}

// parseValueInto 解析一个值节点并挂到 parent。值可能是 OBJECT/ARRAY/标量/裸标识符；
// 无法识别时产生 ERROR_ELEMENT。
func (p *parser) parseValueInto(parent *Node) {
	t := p.peek()
	if t == nil {
		return
	}
	switch t.Type {
	case EWhitespace, ELineComment, EBlockComment:
		// 顶层/值位的 trivia：官方直接挂叶子，不包 error。
		add(parent, leaf(t))
		p.pos++
	case ELCurly:
		add(parent, p.parseObject())
	case ELBrack:
		add(parent, p.parseArray())
	case EDoubleStr, ESingleStr:
		add(parent, p.wrap(EStringLit))
	case ENumber:
		add(parent, p.wrap(ENumberLit))
	case ETrue, EFalse:
		add(parent, p.wrap(EBoolLit))
	case ENull:
		add(parent, p.wrap(ENullLit))
	case EIdentifier:
		add(parent, p.wrap(EReference))
	default:
		// 未知 token：作为 ERROR_ELEMENT 包裹
		err := composite(EErrorElem)
		add(err, leaf(t))
		finish(err, p.src)
		add(parent, err)
		p.pos++
	}
}

// parseObject 解析 {...}。白空格/comment 作为叶子直接挂 OBJECT。
func (p *parser) parseObject() *Node {
	n := composite(EObject)
	// 消费 {
	add(n, leaf(p.peek()))
	p.pos++
	for {
		p.skipTrivia(n)
		t := p.peek()
		if t == nil {
			break
		}
		if t.Type == ERCurly {
			add(n, leaf(t))
			p.pos++
			break
		}
		if t.Type == EComma {
			add(n, leaf(t))
			p.pos++
			continue
		}
		// property 或错误恢复
		if t.Type == EDoubleStr || t.Type == ESingleStr || t.Type == EIdentifier {
			add(n, p.parseProperty())
			continue
		}
		// 其它 token：官方错误恢复把裸值包成 PROPERTY（value + 尾部零宽 error）。
		prop := composite(EProperty)
		p.parseValueInto(prop)
		add(prop, p.emptyError(p.src))
		finish(prop, p.src)
		add(n, prop)
	}
	finish(n, p.src)
	return n
}

// parseProperty 解析 key : value，含中间的空白/comment。
func (p *parser) parseProperty() *Node {
	n := composite(EProperty)
	// key
	t := p.peek()
	if t.Type == EDoubleStr || t.Type == ESingleStr {
		add(n, p.wrap(EStringLit))
	} else {
		add(n, p.wrap(EReference))
	}
	// 冒号前空白属于 PROPERTY（官方 "b" : 2 区间含冒号前空白）。
	p.skipTrivia(n)
	if p.at(EColon) {
		add(n, leaf(p.peek()))
		p.pos++
		// 冒号后：先窥视跳过 trivia 后是否有合法 value；无则零宽 error，
		// 且 trivia 不计入 PROPERTY（官方留在外层容器）。
		save := p.pos
		p.skipTrivia(n)
		t := p.peek()
		if t == nil || t.Type == ERCurly || t.Type == EComma || t.Type == ERBrack {
			// 回滚 trivia：既不算 PROPERTY 子节点，也不推进游标；
			// 零宽 error 取 trivia 起点（官方 [{ 后首个空白位置]）。
			skipped := p.pos - save
			n.Children = n.Children[:len(n.Children)-skipped]
			if skipped > 0 {
				p.pos = save
				add(n, &Node{Type: EErrorElem, StartU16: p.toks[save].StartU16,
					EndU16: p.toks[save].StartU16, StartByte: p.toks[save].StartByte,
					EndByte: p.toks[save].StartByte, Text: "", Leaf: true})
			} else {
				add(n, p.emptyError(p.src))
			}
		} else {
			p.parseValueInto(n)
		}
	} else {
		// 缺冒号：回滚 key 后空白（官方 PROPERTY 区间只到 key），加零宽 error。
		// 空白 token 起点即 error 位置。
		last := n.Children[len(n.Children)-1]
		if last.Type == EWhitespace || last.Type == ELineComment || last.Type == EBlockComment {
			errPos := last.StartU16
			errByte := last.StartByte
			n.Children = n.Children[:len(n.Children)-1]
			p.pos--
			add(n, &Node{Type: EErrorElem, StartU16: errPos, EndU16: errPos,
				StartByte: errByte, EndByte: errByte, Text: "", Leaf: true})
		} else {
			add(n, p.emptyError(p.src))
		}
	}
	finish(n, p.src)
	return n
}

// emptyError 造零宽 ERROR_ELEMENT（区间取当前 token 起点，无子节点）。
func (p *parser) emptyError(src string) *Node {
	u16, b := 0, 0
	if t := p.peek(); t != nil {
		u16, b = t.StartU16, t.StartByte
	}
	return &Node{Type: EErrorElem, StartU16: u16, EndU16: u16,
		StartByte: b, EndByte: b, Text: "", Leaf: true}
}

// parseArray 解析 [...]。
func (p *parser) parseArray() *Node {
	n := composite(EArray)
	add(n, leaf(p.peek()))
	p.pos++
	for {
		p.skipTrivia(n)
		t := p.peek()
		if t == nil {
			break
		}
		if t.Type == ERBrack {
			add(n, leaf(t))
			p.pos++
			break
		}
		if t.Type == EComma {
			add(n, leaf(t))
			p.pos++
			// 连续逗号：第二个逗号官方包成 ERROR_ELEMENT > 逗号。
			if p.at(EComma) {
				err := composite(EErrorElem)
				add(err, leaf(p.peek()))
				finish(err, p.src)
				add(n, err)
				p.pos++
			}
			continue
		}
		p.parseValueInto(n)
	}
	finish(n, p.src)
	return n
}

// DumpSEXpr 导出与 IDEA 侧完全同格式的 SExpr。
func (t *ParseTree) DumpSEXpr() string {
	var b strings.Builder
	dumpNode(t.Root, &b)
	return b.String()
}

func dumpNode(n *Node, b *strings.Builder) {
	b.WriteByte('(')
	b.WriteString(string(n.Type))
	b.WriteByte(' ')
	b.WriteByte('[')
	b.WriteString(itoa(n.StartU16))
	b.WriteByte(',')
	b.WriteString(itoa(n.EndU16))
	b.WriteString(") ")
	b.WriteString(quote(n.Text))
	for _, c := range n.Children {
		b.WriteByte(' ')
		dumpNode(c, b)
	}
	b.WriteByte(')')
}

func dumpTokens(toks []Token) string {
	var b strings.Builder
	for _, t := range toks {
		b.WriteString(string(t.Type))
		b.WriteByte('[')
		b.WriteString(itoa(t.StartU16))
		b.WriteByte(',')
		b.WriteString(itoa(t.EndU16))
		b.WriteString(") ")
		b.WriteString(quote(t.Text))
		b.WriteByte('\n')
	}
	return b.String()
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	neg := n < 0
	if neg {
		n = -n
	}
	var buf [20]byte
	i := len(buf)
	for n > 0 {
		i--
		buf[i] = byte('0' + n%10)
		n /= 10
	}
	if neg {
		i--
		buf[i] = '-'
	}
	return string(buf[i:])
}

// quote 与 IDEA 侧 quote() 完全一致。
func quote(s string) string {
	var b strings.Builder
	b.WriteByte('"')
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch c {
		case '"':
			b.WriteString("\\\"")
		case '\\':
			b.WriteString("\\\\")
		case '\n':
			b.WriteString("\\n")
		case '\r':
			b.WriteString("\\r")
		case '\t':
			b.WriteString("\\t")
		default:
			if c < 0x20 {
				b.WriteString("\\x")
				const hex = "0123456789abcdef"
				b.WriteByte(hex[c>>4])
				b.WriteByte(hex[c&0xF])
			} else {
				b.WriteByte(c)
			}
		}
	}
	b.WriteByte('"')
	return b.String()
}
