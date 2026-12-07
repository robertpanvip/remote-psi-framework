package tsgo

import (
	"hash/fnv"
	"strconv"
)

// ─────────────────────────────────────────────────────────────────────────────
// 三层能力边界（整改 Step7：LocalTokenTree / SyntaxTree / SemanticModel）
//
// 本桥接刻意只产出「Token Tree」：词法级、稳定 ID、扁平的一层子节点树，
// 供 IDEA 侧零 RPC 的 findElementAt / 命名元素 / 引用定位使用。
//
//   LocalTokenTree（本包，随 Snapshot 不可变发布）
//     ParseTokens/scanTokens → tsNode{NodeID,TypeID,Flags,ParentID,Name,StartByte,EndByte}
//     节点类型只有上表 token 级 typeId；不含任何语法树结构，也不含语义。
//     ParserVersionTSGo 是这个 token 树的 ABI 版本（改这里必须升版本）。
//
//   SyntaxTree（tsgo 内部，不跨 ABI 边界）
//     真实 TS AST 由 tsc/tsgo LSP 子进程持有，本框架既不序列化也不缓存它；
//     IDEA 侧永远看不到 SyntaxTree，只能通过下面的 SemanticModel RPC 间接取语义。
//
//   SemanticModel（tsgo LSP，经语义 RPC 跨进程）
//     DIAGNOSE/DEFINITION/REFERENCES/RESOLVE/FIND_USAGES/RENAME/COMPLETE。
//     返回值为 UTF-16 offset + nodeId，用 LocalTokenTree 的坐标解释；
//     每个请求必须携带 expectedVersion，服务端事前拒绝过期版本（见 cmd/tsgoserver/main.go）。
//
// 关键约束：语义结果只在「与 expectedVersion 同一代 Snapshot」上解释才有意义。
// 换代后旧 nodeId 虽稳定，但 offset 语义随文本改变，故过期结果必须丢弃而非回退使用。
// ─────────────────────────────────────────────────────────────────────────────
const (
	// CapabilityLayer 标识一条数据是三层中的哪一层（文档与测试用，非 ABI 字段）。
	CapabilityLayerLocalTokenTree = "localTokenTree"
	CapabilityLayerSyntaxTree     = "syntaxTree"
	CapabilityLayerSemanticModel  = "semanticModel"
)

// 局部 typeId：仅在本桥接语言内有意义（languageId = LanguageIDTSGo）。
// 这里刻意只做 token 级 PSI 树：真实 AST/语义由 tsgo 负责，
// 我们只提供足够供 findElementAt / 命名元素 / 引用定位的节点。
const (
	TypeFile        uint32 = 1
	TypeIdentifier  uint32 = 2
	TypeNumber      uint32 = 3
	TypeString      uint32 = 4
	TypeKeyword     uint32 = 5
	TypePunct       uint32 = 6
	TypeComment     uint32 = 7
	TypeWhitespace  uint32 = 8
)

// LanguageIDTSGo 是本桥接语言在 ABI v2 Header 中的身份。
const LanguageIDTSGo uint32 = 2

// ParserVersionTSGo 表示本桥接层的 TS token 树版本。
const ParserVersionTSGo uint32 = 1

type tsNode struct {
	NodeID   uint64
	TypeID   uint32
	Flags    uint32
	ParentID uint64
	Name     string
	StartByte uint32
	EndByte   uint32
}

type tsParseResult struct {
	Source string
	Nodes  []tsNode
	// idIndex：nodeId -> Nodes 下标的惰性哈希（NodeByID 用），由首次调用构建。
	idIndex map[uint64]int
}

func stableID(path string) uint64 {
	h := fnv.New64a()
	_, _ = h.Write([]byte(path))
	return h.Sum64()
}

func childPath(parent string, typeID uint32, name string, ordinal int) string {
	return parent + "/" + strconv.FormatUint(uint64(typeID), 10) +
		":" + name + "#" + strconv.Itoa(ordinal)
}

func isIdentStart(r rune) bool {
	return r == '_' || r == '$' ||
		(r >= 'a' && r <= 'z') ||
		(r >= 'A' && r <= 'Z') ||
		r > 127
}

func isIdentPart(r rune) bool {
	return isIdentStart(r) || (r >= '0' && r <= '9')
}

func runeAt(s string, i int) (rune, int) {
	c := s[i]
	switch {
	case c < 0x80:
		return rune(c), 1
	case c&0xE0 == 0xC0 && i+1 < len(s):
		return rune(c&0x1F)<<6 | rune(s[i+1]&0x3F), 2
	case c&0xF0 == 0xE0 && i+2 < len(s):
		return rune(c&0x0F)<<12 | rune(s[i+1]&0x3F)<<6 | rune(s[i+2]&0x3F), 3
	case c&0xF8 == 0xF0 && i+3 < len(s):
		return rune(c&0x07)<<18 | rune(s[i+1]&0x3F)<<12 | rune(s[i+2]&0x3F)<<6 | rune(s[i+3]&0x3F), 4
	default:
		return rune(c), 1
	}
}

// keywords 是 token 树里单独建模的 TS 关键字。
var keywords = map[string]bool{
	"function": true, "return": true, "const": true, "let": true, "var": true,
	"if": true, "else": true, "for": true, "while": true, "class": true,
	"interface": true, "type": true, "import": true, "export": true,
	"new": true, "true": true, "false": true, "null": true, "undefined": true,
	"async": true, "await": true, "try": true, "catch": true, "finally": true,
}

func scanWhitespace(src string, i int) int {
	j := i
	for j < len(src) {
		c := src[j]
		if c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '\v' {
			j++
			continue
		}
		break
	}
	return j
}

func scanNumber(src string, i int) int {
	j := i
	for j < len(src) {
		c := src[j]
		if (c >= '0' && c <= '9') || c == '.' {
			j++
			continue
		}
		if (c == 'x' || c == 'X') && j == i+1 && src[i] == '0' {
			j++
			continue
		}
		break
	}
	return j
}

func scanString(src string, i int) (int, bool) {
	quote := src[i]
	j := i + 1
	for j < len(src) {
		if src[j] == '\\' {
			j += 2
			continue
		}
		if src[j] == quote {
			j++
			return j, true
		}
		j++
	}
	return len(src), false
}

func scanPunct(src string, i int) int {
	// 按最长优先匹配常见 TS 运算符。
	multi := []string{"===", "!==", "==", "!=", "<=", ">=", "&&", "||", "=>", "??.", "?.", "??", "++", "--", "+=", "-=", "*=", "/=", "%="}
	for _, p := range multi {
		if i+len(p) <= len(src) && src[i:i+len(p)] == p {
			return i + len(p)
		}
	}
	return i + 1
}

// scanTokens 把 TS 源码切成 token 级节点。只做词法，不做 AST。
func scanTokens(src string) []tsNode {
	rootID := stableID("/ts-file")
	root := tsNode{
		NodeID: rootID, TypeID: TypeFile, ParentID: 0,
		Name: "", StartByte: 0, EndByte: uint32(len(src)),
	}
	nodes := []tsNode{root}
	ordinals := map[string]int{}
	add := func(typeID uint32, name string, start, end int) uint64 {
		key := strconv.FormatUint(rootID, 10) + "|" + strconv.FormatUint(uint64(typeID), 10) + "|" + name
		ord := ordinals[key]
		ordinals[key] = ord + 1
		path := childPath(strconv.FormatUint(rootID, 10), typeID, name, ord)
		id := stableID(path)
		flags := uint32(1) // FlagLeaf：token 节点都是叶子
		if typeID == TypeIdentifier {
			flags |= 2 // FlagNamed：标识符物化为 PsiNamedElement
		}
		if name == "" {
			name = src[start:end]
		}
		nodes = append(nodes, tsNode{
			NodeID: id, TypeID: typeID, Flags: flags, ParentID: rootID,
			Name: name, StartByte: uint32(start), EndByte: uint32(end),
		})
		return id
	}

	i := 0
	for i < len(src) {
		wsEnd := scanWhitespace(src, i)
		if wsEnd > i {
			add(TypeWhitespace, "", i, wsEnd)
			i = wsEnd
			continue
		}
		c := src[i]
		// 注释
		if c == '/' && i+1 < len(src) && (src[i+1] == '/' || src[i+1] == '*') {
			if src[i+1] == '/' {
				j := i + 2
				for j < len(src) && src[j] != '\n' {
					j++
				}
				add(TypeComment, "", i, j)
				i = j
				continue
			}
			j := i + 2
			for j+1 < len(src) && !(src[j] == '*' && src[j+1] == '/') {
				j++
			}
			if j+1 < len(src) {
				j += 2
			} else {
				j = len(src)
			}
			add(TypeComment, "", i, j)
			i = j
			continue
		}
		// 字符串 / 模板串
		if c == '"' || c == '\'' || c == '`' {
			j, _ := scanString(src, i)
			add(TypeString, "", i, j)
			i = j
			continue
		}
		// 数字
		if c >= '0' && c <= '9' {
			j := scanNumber(src, i)
			add(TypeNumber, "", i, j)
			i = j
			continue
		}
		// 标识符 / 关键字
		r, _ := runeAt(src, i)
		if isIdentStart(r) {
			j := i
			for j < len(src) {
				rr, sz := runeAt(src, j)
				if !isIdentPart(rr) {
					break
				}
				j += sz
			}
			text := src[i:j]
			if keywords[text] {
				add(TypeKeyword, text, i, j)
			} else {
				add(TypeIdentifier, text, i, j)
			}
			i = j
			continue
		}
		// 标点 / 运算符
		j := scanPunct(src, i)
		add(TypePunct, "", i, j)
		i = j
	}
	return nodes
}

func tsToLogical(nodes []tsNode) []LogicalNodeForSnapshot {
	out := make([]LogicalNodeForSnapshot, 0, len(nodes))
	for _, n := range nodes {
		out = append(out, LogicalNodeForSnapshot{
			NodeID: n.NodeID, TypeID: n.TypeID, Flags: n.Flags,
			ParentID: n.ParentID, Name: n.Name,
			StartByte: n.StartByte, EndByte: n.EndByte,
		})
	}
	return out
}

// LogicalNodeForSnapshot 与 snapshot.LogicalNode 的字段形状保持一致，
// 避免本包依赖具体 Snapshot 包（由调用方做最终转换）。
type LogicalNodeForSnapshot struct {
	NodeID    uint64
	TypeID    uint32
	Flags     uint32
	ParentID  uint64
	Name      string
	StartByte uint32
	EndByte   uint32
}

// ParseTokens 是对外的 token 级 TS 解析入口。
func ParseTokens(src string) *tsParseResult {
	return &tsParseResult{Source: src, Nodes: scanTokens(src)}
}

// NodeAtOffset 返回覆盖 UTF-16 offset 的 token 节点；找不到返回 nil。
// off 参数是 UTF-16 code unit 偏移（与 Snapshot/IDEA Document 对齐）。
//
// 整改 P1-6：scanTokens 产出的 token 按 StartByte 单调递增且互不重叠，
// 故用二分查找替代旧版 O(n) 线性扫描（大文件高频调用场景）。
func (r *tsParseResult) NodeAtOffset(off int) *tsNode {
	if off < 0 {
		return nil
	}
	byteOff := r.byteOffsetForUtf16(off)
	// 排除 File 根节点（index 0），从 index 1 开始二分。
	lo, hi := 1, len(r.Nodes)-1
	pos := -1
	for lo <= hi {
		mid := (lo + hi) / 2
		if int(r.Nodes[mid].StartByte) <= byteOff {
			pos = mid
			lo = mid + 1
		} else {
			hi = mid - 1
		}
	}
	if pos < 1 {
		return nil
	}
	n := &r.Nodes[pos]
	if int(n.StartByte) <= byteOff && byteOff < int(n.EndByte) {
		return n
	}
	return nil
}

// NodeIDAtOffset 返回覆盖 UTF-16 offset 的节点 ID；0 表示未命中。
func (r *tsParseResult) NodeIDAtOffset(off int) uint64 {
	n := r.NodeAtOffset(off)
	if n == nil {
		return 0
	}
	return n.NodeID
}

// NodeByID 返回指定稳定 ID 的节点；找不到返回 nil。
// 整改 P1-6：惰性建立 nodeId -> index 哈希，替代 O(n) 线性扫描。
func (r *tsParseResult) NodeByID(id uint64) *tsNode {
	if r.idIndex == nil {
		idx := make(map[uint64]int, len(r.Nodes))
		for i := range r.Nodes {
			idx[r.Nodes[i].NodeID] = i
		}
		r.idIndex = idx
	}
	if pos, ok := r.idIndex[id]; ok {
		return &r.Nodes[pos]
	}
	return nil
}

// byteOffsetForUtf16 把 UTF-16 偏移映射回 UTF-8 字节偏移。
func (r *tsParseResult) byteOffsetForUtf16(off int) int {
	units := 0
	i := 0
	for i < len(r.Source) && units < off {
		rr, size := runeAt(r.Source, i)
		units += utf16RuneLen(rr)
		if units > off {
			return i
		}
		i += size
	}
	return i
}

// utf16OffsetForByte 把 UTF-8 字节偏移映射为 UTF-16 偏移。
func (r *tsParseResult) utf16OffsetForByte(byteOff int) int {
	if byteOff > len(r.Source) {
		byteOff = len(r.Source)
	}
	units := 0
	i := 0
	for i < byteOff {
		rr, size := runeAt(r.Source, i)
		units += utf16RuneLen(rr)
		i += size
	}
	return units
}
