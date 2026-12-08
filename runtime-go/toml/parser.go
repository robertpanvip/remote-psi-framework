package toml

import "strings"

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
//
// 双关 token 在 token dump 中保留原始类型，只在 PSI 树中 remap，这正是官方行为。
type parser struct {
	toks             []Token
	pos              int
	src              string
	lastKVError      bool // 最近一次 parseKeyValue 是否经错误恢复态构造
	lastHeaderClosed int  // 最近一次 parseTableHeader 成功闭合的 ']' 个数
}

func (p *parser) cur() *Token {
	if p.pos < len(p.toks) {
		return &p.toks[p.pos]
	}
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
	// 注意：BARE_KEY 不是合法 value（裸键只能作 key）。BARE_KEY_OR_NUMBER /
	// BARE_KEY_OR_BOOLEAN / BARE_KEY_OR_DATE 在 value 位才 remap 成标量。
	case EBareKeyOrNumber, EBareKeyOrBoolean, EBareKeyOrDate,
		EBasicString, ELiteralString, EMultiBasicString, EMultiLiteralStr,
		ENumber, EBoolean, EDateTime:
		return true
	}
	return false
}

// remapLiteral 把双关 token 映射到 LITERAL 内的 elementType。
func remapLiteral(t ElementType) ElementType {
	switch t {
	case EBareKeyOrNumber:
		return ENumber
	case EBareKeyOrBoolean:
		return EBoolean
	case EBareKeyOrDate:
		return EDateTime
	}
	return t
}

func leafOf(t *Token, typ ElementType) *Node {
	return &Node{Type: typ, StartUTF16: t.StartUTF16, EndUTF16: t.EndUTF16, Text: t.Text}
}

// parseKey 解析 KEY ::= KEY_SEGMENT ('.' KEY_SEGMENT)*；KEY_SEGMENT 包裹一个 BARE_KEY。
func (p *parser) parseKey() *Node {
	key := &Node{Type: EKey}
	if p.pos >= len(p.toks) {
		return key
	}
	start := p.toks[p.pos].StartUTF16
	key.StartUTF16 = start
	for {
		seg := &Node{Type: EKeySegment}
		t := p.cur()
		if t == nil {
			break
		}
		seg.StartUTF16 = t.StartUTF16
		// KEY_SEGMENT 包裹 key 位 token：bare/dual/number -> BARE_KEY；
		// 引号 key（BASIC_STRING / LITERAL_STRING）保留原 elementType。
		if isKeySegmentToken(t.Type) {
			typ := EBareKey
			if t.Type == EBasicString || t.Type == ELiteralString {
				typ = t.Type
			}
			seg.Children = append(seg.Children, leafOf(p.advance(), typ))
			seg.EndUTF16 = seg.Children[0].EndUTF16
			key.Children = append(key.Children, seg)
		} else {
			break
		}
		// DOT 前后允许 WS（"a . b"）：仅当跳过 WS 后确实是 DOT、且 DOT 后
		// （跳过 WS）确有合法 segment 时，才把 WS+DOT+WS 并入 KEY。
		// 否则（如 "a..b" 的连续 DOT）不吞，KEY 在此结束。
		j := p.pos
		for j < len(p.toks) && p.toks[j].Type == EWhitespace {
			j++
		}
		if j < len(p.toks) && p.toks[j].Type == EDot {
			k := j + 1
			for k < len(p.toks) && p.toks[k].Type == EWhitespace {
				k++
			}
			if k < len(p.toks) && isKeySegmentToken(p.toks[k].Type) {
				for p.pos < j {
					key.Children = append(key.Children, leafOf(p.advance(), EWhitespace))
				}
				key.Children = append(key.Children, leafOf(p.advance(), EDot))
				for p.pos < k {
					key.Children = append(key.Children, leafOf(p.advance(), EWhitespace))
				}
				continue
			}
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
	return t == EBareKey || t == EBareKeyOrNumber || t == EBareKeyOrBoolean ||
		t == EBareKeyOrDate || t == EDateTime || t == ENumber ||
		t == EBasicString || t == ELiteralString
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
	p.lastKVError = false
	kv := &Node{Type: EKeyValue}
	first := p.advance()
	kv.StartUTF16 = first.StartUTF16
	// 构造 KEY（first 已消费，需回退一位复用 parseKey）
	p.pos--
	key := p.parseKey()
	kv.Children = append(kv.Children, key)
	// WS before '='：只吞非换行 WS。含换行的 WS 结束 KEY_VALUE（其后的
	// token 归 FILE/TABLE），不并入当前 KEY_VALUE。
	for p.at(EWhitespace) && !strings.ContainsAny(p.cur().Text, "\n\r") {
		kv.Children = append(kv.Children, leafOf(p.advance(), EWhitespace))
	}
	if !p.at(EEq) {
		p.lastKVError = true
		// key 后缺 '='：PsiBuilder 进入错误恢复。跳过非法 token（连同其间的
		// 非换行 WS）寻找 '='。一旦在恢复中找到 '='，KEY_VALUE 之后的所有
		// token 都裸挂，保留原始 elementType——不再构造 LITERAL/ARRAY/
		// INLINE_TABLE 节点，也不 remap 双关 token（IDEA 的错误区行为）。
		savedPos := p.pos
		dotSeen := false
		recovered := false
		for p.pos < len(p.toks) {
			ct := p.cur().Type
			// 非换行 WS：仅当其后（跳过连续 WS）确有 '=' 时才吞并入 KEY_VALUE。
			// 含换行的 WS 终止 KEY_VALUE，留给 FILE。
			if ct == EWhitespace {
				j := p.pos
				hasNL := false
				for j < len(p.toks) && p.toks[j].Type == EWhitespace {
					if strings.ContainsAny(p.toks[j].Text, "\n\r") {
						hasNL = true
					}
					j++
				}
				if !hasNL && j < len(p.toks) && p.toks[j].Type == EEq {
					for p.pos < j {
						kv.Children = append(kv.Children, leafOf(p.advance(), EWhitespace))
					}
					continue
				}
				break
			}
			if ct == EComment || ct == ELBrack || ct == ELCurly {
				break
			}
			if strings.ContainsAny(p.toks[p.pos].Text, "\n\r") {
				break
			}
			if ct == EEq {
				break
			}
			// ']'/'}' 出现在缺 '=' 的 KEY 后：PsiBuilder 在消费它之前
			// 插入零长度 error，然后把它裸挂进 KEY_VALUE 并停止恢复。
			if ct == ERBrack || ct == ERCurly {
				end := kv.EndOfLast()
				kv.Children = append(kv.Children, &Node{Type: EErrorElem, StartUTF16: end, EndUTF16: end})
				kv.Children = append(kv.Children, leafOf(p.advance(), ct))
				recovered = true
				break
			}
			tok := p.advance()
			if ct == EDot && dotSeen {
				err := &Node{Type: EErrorElem, StartUTF16: tok.StartUTF16, EndUTF16: tok.EndUTF16}
				err.Children = append(err.Children, leafOf(tok, tok.Type))
				kv.Children = append(kv.Children, err)
			} else {
				kv.Children = append(kv.Children, leafOf(tok, tok.Type))
			}
			if ct == EDot {
				dotSeen = true
			}
			recovered = true
		}
		if p.at(EEq) {
			kv.Children = append(kv.Children, leafOf(p.advance(), EEq))
			// 恢复态的 '=' 之后：所有 token 裸挂并保留原始类型，直到含换行
			// 的 WS（结束 KEY_VALUE，留给 FILE）或 EOF。不插入零长度 error。
			for p.pos < len(p.toks) {
				t := p.cur()
				if t.Type == EWhitespace && strings.ContainsAny(t.Text, "\n\r") {
					break
				}
				kv.Children = append(kv.Children, leafOf(p.advance(), t.Type))
			}
			kv.finish()
			return kv
		}
		if !recovered || p.pos == savedPos {
			end := kv.EndOfLast()
			kv.Children = append(kv.Children, &Node{Type: EErrorElem, StartUTF16: end, EndUTF16: end})
		}
		kv.finish()
		return kv
	} else {
		kv.Children = append(kv.Children, leafOf(p.advance(), EEq))
	}
	// '=' 后的 WS：仅当不含换行且其后的确有合法 value 时才并入 KEY_VALUE。
	// 换行（\n/\r）结束 KEY_VALUE，其后的 token 成为新的顶层项。
	j := p.pos
	hasNewline := false
	for j < len(p.toks) && p.toks[j].Type == EWhitespace {
		if strings.ContainsAny(p.toks[j].Text, "\n\r") {
			hasNewline = true
		}
		j++
	}
	hasValue := !hasNewline && j < len(p.toks) && (isValueToken(p.toks[j].Type) ||
		p.toks[j].Type == ELCurly || p.toks[j].Type == ELBrack)
	if !hasValue {
		// 缺合法 value：插入零长度 ERROR_ELEMENT（在 '=' 之后）。
		end := kv.EndOfLast()
		kv.Children = append(kv.Children, &Node{Type: EErrorElem, StartUTF16: end, EndUTF16: end})
		if hasNewline {
			// 换行结束 KEY_VALUE：WS 与后续 token 留给 FILE。
			kv.finish()
			return kv
		}
		// 无换行：吞掉 WS 和非法 value token（裸挂）进 KEY_VALUE。
		for p.at(EWhitespace) {
			kv.Children = append(kv.Children, leafOf(p.advance(), EWhitespace))
		}
		// 连续 BAD_CHARACTER 都裸挂进 KEY_VALUE（不再单独包 ERROR）。
		for p.pos < len(p.toks) && p.cur().Type == EBadCharacter {
			kv.Children = append(kv.Children, leafOf(p.advance(), EBadCharacter))
		}
		if p.pos < len(p.toks) {
			ct := p.cur().Type
			if ct != EWhitespace && ct != EComment && ct != ELBrack {
				bad := p.advance()
				kv.Children = append(kv.Children, leafOf(bad, remapLiteral(bad.Type)))
			}
		}
		kv.finish()
		return kv
	}
	for p.at(EWhitespace) {
		kv.Children = append(kv.Children, leafOf(p.advance(), EWhitespace))
	}
	if p.at(ELCurly) {
		kv.Children = append(kv.Children, p.parseInlineTable())
	} else if p.at(ELBrack) {
		kv.Children = append(kv.Children, p.parseArray())
	} else if isValueToken(p.cur().Type) {
		kv.Children = append(kv.Children, p.parseLiteral())
	}
	kv.finish()
	return kv
}

// EndOfLast 返回最后一个 child 的 EndUTF16（或 kv 起点）。
func (n *Node) EndOfLast() int {
	if len(n.Children) > 0 {
		return n.Children[len(n.Children)-1].EndUTF16
	}
	return n.StartUTF16
}

// finish 收尾 kv 的 EndUTF16。
func (n *Node) finish() {
	n.EndUTF16 = n.StartUTF16
	if len(n.Children) > 0 {
		n.EndUTF16 = n.Children[len(n.Children)-1].EndUTF16
	}
}

// parseTableHeader 解析 TABLE_HEADER ::= '[' KEY ']' | '[[' KEY ']]'。
func (p *parser) parseTableHeader() *Node {
	th := &Node{Type: ETableHeader}
	open := p.advance() // '['
	th.StartUTF16 = open.StartUTF16
	th.Children = append(th.Children, leafOf(open, ELBrack))
	// '[['
	isArray := p.at(ELBrack)
	if isArray {
		th.Children = append(th.Children, leafOf(p.advance(), ELBrack))
		// Grammar-Kit：'[[ KEY ]]' 之后若紧跟 '['（非 KEY），PsiBuilder
		// 期望 KEY 失败，插入零长度 error，随后该 '[' 作为普通 token 保留。
		if p.at(ELBrack) {
			end := th.EndOfLast()
			th.Children = append(th.Children, &Node{Type: EErrorElem, StartUTF16: end, EndUTF16: end})
		}
	}
	// 表头起始处的 WS：仅当跳过连续 WS 后确有 KEY 时吞入表头
	// （`[\n a]`）；否则（如 `[\n`、COMMENT）把换行 WS 留给 FILE。
	{
		j := p.pos
		for j < len(p.toks) && p.toks[j].Type == EWhitespace {
			j++
		}
		if j < len(p.toks) && isKeyStart(p.toks[j].Type) {
			for p.pos < j {
				th.Children = append(th.Children, leafOf(p.advance(), EWhitespace))
			}
		}
	}
	insertedZeroErr := false
	if isArray && p.at(ELBrack) {
		// 上面 '[[ ' 分支已插入零长度 error，避免重复。
		insertedZeroErr = true
	}
	if isKeyStart(p.curType()) {
		th.Children = append(th.Children, p.parseKey())
	} else if !insertedZeroErr {
		// 非 KEY 起点（含空表头 []）插入零长度 ERROR_ELEMENT。
		end := th.EndOfLast()
		th.Children = append(th.Children, &Node{Type: EErrorElem, StartUTF16: end, EndUTF16: end})
		insertedZeroErr = true // 已进入恢复态，循环内异常 token 不再单独包 ERROR
	}
	closed := 0
	need := 1
	if isArray {
		need = 2
	}
	nest := 0 // header 内嵌套的 '[' 深度（如 "[1,[2,3]]"）
	// 起始已插入零长度 error（空表头/非 KEY 起点）意味着 PsiBuilder 已进入
	// 恢复态，循环内第一个异常 token 不再单独包 ERROR，而是裸挂。
	headerErrorSeen := insertedZeroErr
	for p.pos < len(p.toks) {
		t := p.cur()
		// 已闭合后紧跟的多余 ']'：包 ERROR_ELEMENT 留在 HEADER 内。
		if closed >= need {
			if t.Type == ERBrack {
				b := p.advance()
				err := &Node{Type: EErrorElem, StartUTF16: b.StartUTF16, EndUTF16: b.EndUTF16}
				err.Children = append(err.Children, leafOf(b, ERBrack))
				th.Children = append(th.Children, err)
				continue
			}
			break
		}
		// 含换行的 WS 结束 HEADER，留给 FILE/TABLE（未闭合则由下面补零长度 error）。
		if t.Type == EWhitespace && strings.ContainsAny(t.Text, "\n\r") {
			break
		}
		p.advance()
		switch t.Type {
		case ELBrack:
			th.Children = append(th.Children, leafOf(t, ELBrack))
			nest++
		case ERBrack:
			th.Children = append(th.Children, leafOf(t, ERBrack))
			if nest > 0 {
				nest--
				continue
			}
			closed++
		case EWhitespace:
			th.Children = append(th.Children, leafOf(t, EWhitespace))
		case EComma, EEq, EDot, ELCurly, ERCurly:
			if !headerErrorSeen {
				err := &Node{Type: EErrorElem, StartUTF16: t.StartUTF16, EndUTF16: t.EndUTF16}
				err.Children = append(err.Children, leafOf(t, t.Type))
				th.Children = append(th.Children, err)
				headerErrorSeen = true
			} else {
				th.Children = append(th.Children, leafOf(t, t.Type))
			}
		default:
			th.Children = append(th.Children, leafOf(t, t.Type))
		}
	}
	if closed < need && !headerErrorSeen && len(th.Children) > 0 && th.Children[len(th.Children)-1].Type != EErrorElem {
		// 未闭合的 '['（含 [[a] 只给了一个 ]）：插入零长度 ERROR_ELEMENT。
		// 若表头内已有显式的 ERROR_ELEMENT（错误恢复已发生），不再补零长度。
		end := th.EndOfLast()
		th.Children = append(th.Children, &Node{Type: EErrorElem, StartUTF16: end, EndUTF16: end})
	}
	p.lastHeaderClosed = closed
	th.finish()
	return th
}

// curType 返回当前 token 类型，EOF 返回 EBadCharacter 哨兵。
func (p *parser) curType() ElementType {
	if p.cur() != nil {
		return p.cur().Type
	}
	return ""
}

// parseInlineTable 解析 INLINE_TABLE ::= '{' (KEY_VALUE (',' KEY_VALUE)*)? '}'。
func (p *parser) parseInlineTable() *Node {
	it := &Node{Type: EInlineTable}
	open := p.advance()
	it.StartUTF16 = open.StartUTF16
	it.Children = append(it.Children, leafOf(open, ELCurly))
	closed := false
	for p.pos < len(p.toks) {
		if p.at(ERCurly) {
			it.Children = append(it.Children, leafOf(p.advance(), ERCurly))
			closed = true
			break
		}
		if p.at(EWhitespace) {
			it.Children = append(it.Children, leafOf(p.advance(), EWhitespace))
			continue
		}
		if p.at(EComma) {
			it.Children = append(it.Children, leafOf(p.advance(), EComma))
			continue
		}
		if isKeyStart(p.cur().Type) {
			it.Children = append(it.Children, p.parseKeyValue())
			continue
		}
		// 异常 token：作为 leaf 保留避免死循环
		badType := p.cur().Type
		it.Children = append(it.Children, leafOf(p.advance(), badType))
	}
	if !closed {
		end := it.EndOfLast()
		it.Children = append(it.Children, &Node{Type: EErrorElem, StartUTF16: end, EndUTF16: end})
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
	closed := false
	for p.pos < len(p.toks) {
		if p.at(ERBrack) {
			arr.Children = append(arr.Children, leafOf(p.advance(), ERBrack))
			closed = true
			break
		}
		if p.at(EWhitespace) {
			arr.Children = append(arr.Children, leafOf(p.advance(), EWhitespace))
			continue
		}
		if p.at(EComma) {
			arr.Children = append(arr.Children, leafOf(p.advance(), EComma))
			continue
		}
		if p.cur() != nil && isValueToken(p.cur().Type) {
			arr.Children = append(arr.Children, p.parseLiteral())
			continue
		}
		badType := p.cur().Type
		arr.Children = append(arr.Children, leafOf(p.advance(), badType))
	}
	if !closed {
		end := arr.EndOfLast()
		arr.Children = append(arr.Children, &Node{Type: EErrorElem, StartUTF16: end, EndUTF16: end})
	}
	arr.EndUTF16 = arr.Children[len(arr.Children)-1].EndUTF16
	return arr
}

func isKeyStart(t ElementType) bool {
	// NUMBER / DATE_TIME 不能起 KEY_VALUE（它们是明确的 value token），
	// 单独出现在根上时由 ERROR_ELEMENT 包裹。
	return t == EBareKey || t == EBareKeyOrNumber || t == EBareKeyOrBoolean ||
		t == EBareKeyOrDate || t == EBasicString || t == ELiteralString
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
	// 根级错误恢复态跟踪：上一个 KEY_VALUE 若经错误恢复构造，其后的换行
	// 会让新行第一个异常 token 成为 ERROR_ELEMENT（IDEA PsiBuilder 行为）。
	prevKVError := false
	prevWasNewline := false

	for p.pos < len(p.toks) {
		t := p.cur()
		switch t.Type {
		case ELCurly:
			// 根上裸 '{'：其后 token 直到 '}' 全部裸挂 FILE。
			// 若紧跟 WS（换行后的 recover 态），连 '{' 也不包 ERROR；
			// 否则（文件开头）把 '{' 包进 ERROR_ELEMENT。
			afterWS := len(root.Children) > 0 && root.Children[len(root.Children)-1].Type == EWhitespace
			open := p.advance()
			if afterWS && !(prevKVError && prevWasNewline) {
				root.Children = append(root.Children, leafOf(open, ELCurly))
			} else {
				err := &Node{Type: EErrorElem, StartUTF16: open.StartUTF16, EndUTF16: open.EndUTF16}
				err.Children = append(err.Children, leafOf(open, ELCurly))
				root.Children = append(root.Children, err)
			}
			prevKVError, prevWasNewline = false, false
			// 花括号深度：嵌套 '{...}' 时第一个 '}' 闭合的是内层，
			// 需等到深度归零的 '}' 才结束裸挂恢复区。
			depth := 1
			for p.pos < len(p.toks) {
				nt := p.advance()
				root.Children = append(root.Children, leafOf(nt, nt.Type)) // 保留原始 token 类型
				if nt.Type == ELCurly {
					depth++
				} else if nt.Type == ERCurly {
					depth--
					if depth <= 0 {
						break
					}
				}
			}
		case EWhitespace, EComment:
			if t.Type == EWhitespace && strings.ContainsAny(t.Text, "\n\r") {
				prevWasNewline = true
			}
			root.Children = append(root.Children, leafOf(p.advance(), t.Type))
		case ELBrack:
			// table header —— 可能是 TABLE 或 ARRAY_TABLE
			th := p.parseTableHeader()
			isArray := len(th.Children) >= 2 && th.Children[1].Type == ELBrack
			container := &Node{Type: ETable}
			if isArray {
				container.Type = EArrayTable
			}
			container.StartUTF16 = th.StartUTF16
			// 完全未闭合的表头（0 个 ']'）：末尾零长度 error 归 TABLE 层，
			// 而非 TABLE_HEADER 内（对照 IDEA 的 "[a" dump）。
			var movedErr *Node
			hasKey := false
			for _, c := range th.Children {
				if c.Type == EKey {
					hasKey = true
				}
			}
			if p.lastHeaderClosed == 0 && hasKey && len(th.Children) > 0 {
				last := th.Children[len(th.Children)-1]
				if last.Type == EErrorElem && last.StartUTF16 == last.EndUTF16 {
					th.Children = th.Children[:len(th.Children)-1]
					th.finish()
					movedErr = last
				}
			}
			container.Children = append(container.Children, th)
			// 吞掉 body：WS / KEY_VALUE / COMMENT，直到下一个 '[' 或 EOF。
			// 官方 grammar 的 NewLineKeyValue = NewLine KeyValue：换行 WS 只在
			// 其后紧跟 KEY_VALUE 时才属于 TABLE；尾随在末尾/下一表头前的 WS
			// 留在 FILE 层（对照 case 3 的 ARRAY_TABLE 结尾换行即挂 FILE）。
			for p.pos < len(p.toks) {
				ct := p.cur().Type
				if ct == ELBrack {
					break
				}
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
			if movedErr != nil {
				container.Children = append(container.Children, movedErr)
			}
			container.EndUTF16 = container.StartUTF16
			if len(container.Children) > 0 {
				container.EndUTF16 = container.Children[len(container.Children)-1].EndUTF16
			}
			root.Children = append(root.Children, container)
		case EBadCharacter:
			// 第一个 BAD_CHARACTER 包进 ERROR_ELEMENT；若紧跟在 WS 之后
			// （recover 态）裸挂。唯一例外：前一个 KEY_VALUE 是错误恢复态且
			// 其后紧跟换行，则新行第一个 BAD 是错误起点，包进 ERROR_ELEMENT。
			bad := p.advance()
			afterWS := len(root.Children) > 0 && root.Children[len(root.Children)-1].Type == EWhitespace
			if !afterWS || (prevKVError && prevWasNewline) {
				err := &Node{Type: EErrorElem, StartUTF16: bad.StartUTF16, EndUTF16: bad.EndUTF16}
				err.Children = append(err.Children, leafOf(bad, EBadCharacter))
				root.Children = append(root.Children, err)
			} else {
				root.Children = append(root.Children, leafOf(bad, EBadCharacter))
			}
			prevKVError, prevWasNewline = false, false
			// 连续 BAD_CHARACTER 裸挂
			for p.at(EBadCharacter) {
				root.Children = append(root.Children, leafOf(p.advance(), EBadCharacter))
			}
		case EEq:
			// 错误恢复中单独出现的 '='（前面的 key 是 BAD_CHARACTER，KEY_VALUE
			// 未能开始）：是文件首个 token 时把 '=' 包进 ERROR_ELEMENT，否则裸挂。
			eq := p.advance()
			isStandalone := len(root.Children) == 0
			if isStandalone {
				err := &Node{Type: EErrorElem, StartUTF16: eq.StartUTF16, EndUTF16: eq.EndUTF16}
				err.Children = append(err.Children, leafOf(eq, EEq))
				root.Children = append(root.Children, err)
			} else {
				root.Children = append(root.Children, leafOf(eq, EEq))
			}
			// '=' 后的恢复区：token 裸挂并保留原始 elementType（不 remap）。
			// 若紧跟含换行的 WS，双关/BARE_KEY/BAD/'{' 是新行错误起点，包 ERROR；
			// 明确标量（NUMBER/DATE_TIME/多行串）裸挂。
			afterNewline := false
			for p.pos < len(p.toks) {
				t := p.advance()
				if t.Type == EWhitespace {
					if strings.ContainsAny(t.Text, "\n\r") {
						afterNewline = true
					}
					root.Children = append(root.Children, leafOf(t, EWhitespace))
					continue
				}
				// 双关 token / BARE_KEY / BAD_CHARACTER / '{' 在换行后是错误起点，
				// 被包进 ERROR_ELEMENT；明确标量（NUMBER / DATE_TIME / 多行串）
				// 只是恢复区里的普通 token，裸挂即可。
				if afterNewline && (isKeyStart(t.Type) || t.Type == ELBrack) {
					err := &Node{Type: EErrorElem, StartUTF16: t.StartUTF16, EndUTF16: t.EndUTF16}
					err.Children = append(err.Children, leafOf(t, t.Type))
					root.Children = append(root.Children, err)
				} else {
					root.Children = append(root.Children, leafOf(t, t.Type))
				}
				afterNewline = false
			}
		default:
			if isKeyStart(t.Type) {
				root.Children = append(root.Children, p.parseKeyValue())
				prevKVError, prevWasNewline = p.lastKVError, false
			} else if isValueToken(t.Type) {
				// 裸标量在根上：若紧跟 WS（recover 态）裸挂，否则包 ERROR_ELEMENT；
				// 唯一例外是前一个错误恢复 KEY_VALUE 后紧跟换行，此时也应包 ERROR。
				tok := p.advance()
				afterWS := len(root.Children) > 0 && root.Children[len(root.Children)-1].Type == EWhitespace
				if !afterWS || (prevKVError && prevWasNewline) {
					err := &Node{Type: EErrorElem, StartUTF16: tok.StartUTF16, EndUTF16: tok.EndUTF16}
					err.Children = append(err.Children, leafOf(tok, tok.Type))
					root.Children = append(root.Children, err)
				} else {
					root.Children = append(root.Children, leafOf(tok, tok.Type))
				}
				prevKVError, prevWasNewline = false, false
			} else {
				// 裸标点（, . ] 等）：紧跟 WS 时（recover 态）裸挂；
				// 否则第一个包进 ERROR_ELEMENT，其后连续裸标点裸挂。
				tok := p.advance()
				afterWS := len(root.Children) > 0 && root.Children[len(root.Children)-1].Type == EWhitespace
				if afterWS {
					root.Children = append(root.Children, leafOf(tok, tok.Type))
				} else {
					err := &Node{Type: EErrorElem, StartUTF16: tok.StartUTF16, EndUTF16: tok.EndUTF16}
					err.Children = append(err.Children, leafOf(tok, tok.Type))
					root.Children = append(root.Children, err)
				}
				for p.pos < len(p.toks) {
					nt := p.cur().Type
					if nt == EWhitespace || nt == EComment || isKeyStart(nt) || isValueToken(nt) || nt == EEq || nt == ELBrack || nt == ELCurly {
						break
					}
					root.Children = append(root.Children, leafOf(p.advance(), nt))
				}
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
	if n.StartUTF16 < len(byteMap) {
		b0 = byteMap[n.StartUTF16]
	}
	if n.EndUTF16 < len(byteMap) {
		b1 = byteMap[n.EndUTF16]
	}
	if b1 < b0 {
		b1 = b0
	}
	n.Text = src[b0:b1]
	for _, c := range n.Children {
		fillText(c, src, byteMap)
	}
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
