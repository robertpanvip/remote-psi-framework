// Package tree 负责把源代码解析成逻辑节点，并分配稳定的 Node ID。
package tree

import (
	"strconv"
)

// FNV-1a 64 常量。等价于 hash/fnv.New64a（已用 10 万随机样本比对 0 差异），
// 内联以消除每节点的 hash 对象分配与 hash.Hash interface 动态派发。
const (
	fnvOffset64 = uint64(14695981039346656037)
	fnvPrime64  = uint64(1099511628211)
)

// stableID 用结构路径生成 64 位 Node ID。
// 路径编码了：父路径 + 节点类型 + 可选名称 + 同名兄弟序号。
// 这样只要节点在树中的"结构位置 + 身份名称"不变，ID 就不变，
// 与它在节点表中的数组下标无关，也与其他位置的插入/删除无关。
func stableID(path string) uint64 {
	h := fnvOffset64
	for i := 0; i < len(path); i++ {
		h ^= uint64(path[i])
		h *= fnvPrime64
	}
	return h
}

// fnv1aBytes 对字节切片做 FNV-1a，供栈 buffer 拼路径后直接哈希（零中间 string）。
func fnv1aBytes(b []byte) uint64 {
	h := fnvOffset64
	for i := 0; i < len(b); i++ {
		h ^= uint64(b[i])
		h *= fnvPrime64
	}
	return h
}

// stableIDChild 生成子节点稳定 ID。
// 路径字节与旧版 childPath(strconv.FormatUint(parentID,10), typeID, name, ord) 完全一致：
//
//	FormatUint(parentID) + "/" + FormatUint(typeID) + ":" + name + "#" + Itoa(ord)
//
// scratch 为栈上缓冲；超长 name 会退化为堆分配，但仅影响性能不影响 ID。
func stableIDChild(parentID uint64, typeID uint32, name string, ord int) uint64 {
	var scratch [96]byte
	b := scratch[:0]
	b = strconv.AppendUint(b, parentID, 10)
	b = append(b, '/')
	b = strconv.AppendUint(b, uint64(typeID), 10)
	b = append(b, ':')
	b = append(b, name...)
	b = append(b, '#')
	b = strconv.AppendInt(b, int64(ord), 10)
	return fnv1aBytes(b)
}

// stableIDFunc 生成函数节点稳定 ID。
// 路径字节与旧版 FormatUint(fileID)+"/func:"+fnName 完全一致。
func stableIDFunc(fileID uint64, name string) uint64 {
	var scratch [96]byte
	b := scratch[:0]
	b = strconv.AppendUint(b, fileID, 10)
	b = append(b, "/func:"...)
	b = append(b, name...)
	return fnv1aBytes(b)
}

// NodeType 常量（协议层 typeId）。
const (
	TypeFile       uint32 = 1
	TypeFunction   uint32 = 2
	TypeParamList  uint32 = 3
	TypeParam      uint32 = 4
	TypeBlock      uint32 = 5
	TypeReturn     uint32 = 6
	TypeIdentifier uint32 = 7
	TypeNumber     uint32 = 8
	TypeWhitespace uint32 = 9
)

// ParseResult 是一次解析的输出。
type ParseResult struct {
	Source string
	Nodes  []LogicalNodeLite
}

// LogicalNodeLite 与 snapshot.LogicalNode 字段对齐的轻量结构，避免循环依赖。
type LogicalNodeLite struct {
	NodeID    uint64
	TypeID    uint32
	Flags     uint32
	ParentID  uint64
	Name      string
	StartByte uint32
	EndByte   uint32
}

// token 是词法单元。
type token struct {
	kind     uint32 // 复用 NodeType 中的 token 类型
	text     string
	startByte int
	endByte   int
}

// isIdentStart 判定标识符首字符（含 Unicode 字母与下划线）。
func isIdentStart(r rune) bool {
	return r == '_' || (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || r > 127
}
func isIdentPart(r rune) bool {
	return isIdentStart(r) || (r >= '0' && r <= '9')
}

// lex 对玩具语言做词法分析。支持：func/return 关键字、标识符、数字、
// 括号 {}()、逗号、分号、空白，以及 UTF-8 多字节字符（含中文）。
// skipWhitespace=true 时不产出空白 token（Parse 本来就过滤掉它们，省去分配与二次扫描）。
func lex(src string, skipWhitespace bool) []token {
	// 预估 token 上限：每个 token 至少占 1 字节（标识符/数字更长，空白被跳过），
	// 预分配避免 append 反复扩容（pprof 显示 lex 占 Parse 分配 55%）。
	capHint := len(src)/2 + 8
	out := make([]token, 0, capHint)
	for i := 0; i < len(src); {
		c := src[i]
		if c == ' ' || c == '\t' || c == '\n' || c == '\r' {
			j := i + 1
			for j < len(src) {
				d := src[j]
				if d == ' ' || d == '\t' || d == '\n' || d == '\r' {
					j++
				} else {
					break
				}
			}
			if !skipWhitespace {
				out = append(out, token{TypeWhitespace, src[i:j], i, j})
			}
			i = j
			continue
		}
		if c == '{' || c == '}' || c == '(' || c == ')' || c == ',' || c == ';' {
			out = append(out, token{uint32(c), src[i : i+1], i, i + 1})
			i++
			continue
		}
		if c >= '0' && c <= '9' {
			j := i + 1
			for j < len(src) && src[j] >= '0' && src[j] <= '9' {
				j++
			}
			out = append(out, token{TypeNumber, src[i:j], i, j})
			i = j
			continue
		}
		// 标识符：按 rune 消费（用索引解码，避免 []byte(src[j:]) 切片分配）
		j := i
		first := true
		for j < len(src) {
			r, size := runeAt(src, j)
			if first {
				if !isIdentStart(r) {
					break
				}
				first = false
			} else {
				if !isIdentPart(r) {
					break
				}
			}
			j += size
		}
		if j > i {
			text := src[i:j]
			kind := TypeIdentifier
			if text == "func" {
				kind = TypeFunction
			} else if text == "return" {
				kind = TypeReturn
			}
			out = append(out, token{kind, text, i, j})
			i = j
			continue
		}
		// 未知字符，单字节跳过
		out = append(out, token{uint32(c), src[i : i+1], i, i + 1})
		i++
	}
	return out
}

// runeAt 从 string 的字节索引 i 解码一个 rune，返回 (rune, 字节宽度)。
// 用索引而非切片，便于编译器内联、避免每次分配。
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

// Parse 把玩具语言源码解析成带稳定 Node ID 的逻辑树。
// 语法（仅用于验证协议与 ID 稳定性，非真实语言）：
//
//	func <name>(<param>,...) { return <expr>; }
func Parse(src string) *ParseResult {
	// 玩具语法中空白不承载结构，字节偏移已保留其位置信息；lex 直接跳过空白，
	// 省去 whitespace token 的分配与原来的二次过滤扫描。
	toks := lex(src, true)
	fileID := stableID("/file")
	root := LogicalNodeLite{NodeID: fileID, TypeID: TypeFile, Name: "", StartByte: 0, EndByte: uint32(len(src))}
	// 预分配：节点数上界约等于 token 数（每 token 最多产出一个节点），
	// 预分配消除 nodes append 的反复扩容（pprof 显示 append 占 addNode 分配 34% 的大头）。
	nodes := make([]LogicalNodeLite, 1, len(toks)+1)
	nodes[0] = root

	// 统计同名兄弟，用于 disambiguator。
	// struct key 替代拼接字符串：省去每节点 2 次 FormatUint + 2 次字符串拼接与哈希重算。
	type ordinalKey struct {
		parentID uint64
		typeID   uint32
		name     string
	}
	ordinals := make(map[ordinalKey]int, len(toks)/4+8)
	addNode := func(typeID uint32, name string, parentID uint64, start, end int) uint64 {
		key := ordinalKey{parentID, typeID, name}
		ord := ordinals[key]
		ordinals[key] = ord + 1
		id := stableIDChild(parentID, typeID, name, ord)
		flags := uint32(0)
		// 叶子 token：标识符、数字、参数名（参数本质是标识符 token）
		if typeID == TypeIdentifier || typeID == TypeNumber || typeID == TypeParam {
			flags |= 1 // FlagLeaf
		}
		if name != "" {
			flags |= 2 // FlagNamed
		}
		nodes = append(nodes, LogicalNodeLite{
			NodeID: id, TypeID: typeID, Flags: flags, ParentID: parentID,
			Name: name, StartByte: uint32(start), EndByte: uint32(end),
		})
		return id
	}

	i := 0
	for i < len(toks) {
		t := toks[i]
		if t.kind == TypeWhitespace {
			i++
			continue
		}
		if t.kind == TypeFunction {
			// func <name> ( params ) { body }
			fnStart := t.startByte
			var fnName string
			j := i + 1
			if j < len(toks) && toks[j].kind == TypeIdentifier {
				fnName = toks[j].text
				j++
			}
			// 函数节点 ID 以名称为身份（不含序号），因此改名才改变 ID
			fnID := stableIDFunc(fileID, fnName)
			fnIndex := len(nodes) // 记录 index，回写 EndByte 时 O(1) 定位（原实现 O(n²)）
			nodes = append(nodes, LogicalNodeLite{
				NodeID: fnID, TypeID: TypeFunction, Flags: 2, ParentID: fileID,
				Name: fnName, StartByte: uint32(fnStart), EndByte: uint32(fnStart),
			})

			// 参数列表
			if j < len(toks) && toks[j].kind == uint32('(') {
				plistID := addNode(TypeParamList, "", fnID, toks[j].startByte, toks[j].endByte)
				j++
				for j < len(toks) && toks[j].kind != uint32(')') {
					if toks[j].kind == TypeIdentifier {
						addNode(TypeParam, toks[j].text, plistID, toks[j].startByte, toks[j].endByte)
					}
					j++
				}
				if j < len(toks) {
					j++ // skip )
				}
			}
			// 函数体
			if j < len(toks) && toks[j].kind == uint32('{') {
				blockID := addNode(TypeBlock, "", fnID, toks[j].startByte, toks[j].endByte)
				j++
				for j < len(toks) && toks[j].kind != uint32('}') {
					if toks[j].kind == TypeWhitespace {
						j++
						continue
					}
					if toks[j].kind == TypeReturn {
						retID := addNode(TypeReturn, "", blockID, toks[j].startByte, toks[j].endByte)
						j++
						// return 后的标识符（引用）
						for j < len(toks) && toks[j].kind != uint32(';') && toks[j].kind != uint32('}') {
							if toks[j].kind == TypeIdentifier || toks[j].kind == TypeNumber {
								addNode(toks[j].kind, toks[j].text, retID, toks[j].startByte, toks[j].endByte)
							}
							j++
						}
						if j < len(toks) && toks[j].kind == uint32(';') {
							j++
						}
						continue
					}
					j++
				}
				if j < len(toks) {
					j++ // skip }
				}
			}
			// 回写函数节点的 EndByte：O(1) 直接定位
			end := fnStart
			if j > i {
				end = toks[j-1].endByte
			}
			nodes[fnIndex].EndByte = uint32(end)
			i = j
			continue
		}
		i++
	}
	return &ParseResult{Source: src, Nodes: nodes}
}

// IDSet 返回当前解析结果的 ID 集合，用于测试 ID 稳定性。
func (r *ParseResult) IDSet() map[uint64]bool {
	m := make(map[uint64]bool, len(r.Nodes))
	for _, n := range r.Nodes {
		m[n.NodeID] = true
	}
	return m
}

// NamesByID 返回 ID -> 名称，便于测试对比。
func (r *ParseResult) NamesByID() map[uint64]string {
	m := make(map[uint64]string, len(r.Nodes))
	for _, n := range r.Nodes {
		if n.Name != "" {
			m[n.NodeID] = n.Name
		}
	}
	return m
}

