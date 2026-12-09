package toml

// 本文件把 Go 移植版 TOML 树（*ParseTree，逐节点对照 IDEA 2026.2 官方
// org.toml.lang 插件、7+ 用例逐字节 parity）桥接成 Snapshot 字节，
// 使其能接入运行时的 byId 本地对象树链路（semantic.NewLocalTreeView）。
//
// 职责边界（与 simplelang/tsgo 桥接一致）：
//   - 只做「结构 + 稳定身份」投影：nodeId、typeId、父子关系、UTF-16 区间、name。
//   - 语义（resolve/references）不在这里——TOML 是声明式配置语言，
//     本轮只做结构层接入（docs/17 §19）。
//   - 不改 parser.go / lexer.go 的任何现有行为，IDEA parity 测试不受影响。

import (
	"fmt"
	"hash/fnv"
	"strconv"
	"unicode/utf8"

	"remote-psi/runtime-go/snapshot"
)

// LanguageIDTOML 是 TOML 在 ABI v2 Header 中的身份。
// 1=toy、2=tsgo、3=simplelang，这里分配 4。
const LanguageIDTOML uint32 = 4

const ParserVersionTOML uint32 = 1

// 语言内局部 typeId（仅在本语言 languageId 内有意义）。
// 按 ElementType 稳定映射；复合节点与 token 分开编号，
// 消费方按 (languageId=4, typeId) 分派，不与其他语言复用。
const (
	// 复合节点（PSI composite）
	TypeFile uint32 = iota + 1
	TypeKeyValue
	TypeKey
	TypeKeySegment
	TypeLiteral
	TypeTable
	TypeTableHeader
	TypeArrayTable
	TypeInlineTable
	TypeArray
	TypeErrorElement

	// token（官方 TomlElementTypes / TomlTokenType）
	TypeBareKey
	TypeBareKeyOrNumber
	TypeBareKeyOrBoolean // ETrue 是同一 ElementType 的别名，共用此 typeId
	TypeBareKeyOrDate
	TypeBasicString
	TypeLiteralString
	TypeMultiBasicString
	TypeMultiLiteralString
	TypeNumber
	TypeBoolean
	TypeDateTime
	TypeComment
	TypeBadCharacter

	// 平台 token
	TypeWhitespace

	// 标点 token（toString 即符号本身）
	TypeEq
	TypeLBracket
	TypeRBracket
	TypeLBrace
	TypeRBrace
	TypeComma
	TypeDot // EDot 的 toString 是空串，仍分配独立 typeId
)

func typeIDOf(e ElementType) uint32 {
	switch e {
	case EFile:
		return TypeFile
	case EKeyValue:
		return TypeKeyValue
	case EKey:
		return TypeKey
	case EKeySegment:
		return TypeKeySegment
	case ELiteral:
		return TypeLiteral
	case ETable:
		return TypeTable
	case ETableHeader:
		return TypeTableHeader
	case EArrayTable:
		return TypeArrayTable
	case EInlineTable:
		return TypeInlineTable
	case EArray:
		return TypeArray
	case EErrorElem:
		return TypeErrorElement
	case EBareKey:
		return TypeBareKey
	case EBareKeyOrNumber:
		return TypeBareKeyOrNumber
	case EBareKeyOrBoolean: // ETrue 同值别名，只写一次避免重复 case
		return TypeBareKeyOrBoolean
	case EBareKeyOrDate:
		return TypeBareKeyOrDate
	case EBasicString:
		return TypeBasicString
	case ELiteralString:
		return TypeLiteralString
	case EMultiBasicString:
		return TypeMultiBasicString
	case EMultiLiteralStr:
		return TypeMultiLiteralString
	case ENumber:
		return TypeNumber
	case EBoolean:
		return TypeBoolean
	case EDateTime:
		return TypeDateTime
	case EComment:
		return TypeComment
	case EBadCharacter:
		return TypeBadCharacter
	case EWhitespace:
		return TypeWhitespace
	case EEq:
		return TypeEq
	case ELBrack:
		return TypeLBracket
	case ERBrack:
		return TypeRBracket
	case ELCurly:
		return TypeLBrace
	case ERCurly:
		return TypeRBrace
	case EComma:
		return TypeComma
	case EDot:
		return TypeDot
	default:
		return 0
	}
}

// isCompositeType 列出所有可能带 children 的复合节点；其余为 leaf token。
// 注意 ERROR_ELEMENT 在错误恢复时可能含子节点，按复合处理（与 simplelang 一致）。
func isCompositeType(e ElementType) bool {
	switch e {
	case EFile, EKeyValue, EKey, EKeySegment, ELiteral,
		ETable, ETableHeader, EArrayTable, EInlineTable, EArray, EErrorElem:
		return true
	}
	return false
}

const (
	flagLeaf  uint32 = 1
	flagNamed uint32 = 2
)

func stableID(path string) uint64 {
	h := fnv.New64a()
	_, _ = h.Write([]byte(path))
	return h.Sum64()
}

func childPath(parent string, typeID uint32, name string, ordinal int) string {
	return parent + "/" + strconv.FormatUint(uint64(typeID), 10) +
		":" + name + "#" + strconv.Itoa(ordinal)
}

// utf16ToByte 把 UTF-16 code unit 偏移反推成 UTF-8 字节偏移。
// Snapshot 的 UTF-16 区间由本桥接显式提供（ExplicitUTF16），byte 偏移仅作完整投影保留。
func utf16ToByte(src string, u uint32) uint32 {
	var byteOff, units uint32
	for i := 0; i < len(src) && units < u; {
		r, size := utf8.DecodeRuneInString(src[i:])
		if r > 0xFFFF {
			units += 2
		} else {
			units++
		}
		byteOff += uint32(size)
		i += size
	}
	return byteOff
}

// LogicalNode 是桥接层与 Snapshot.Builder 之间的形状对齐结构。
type LogicalNode struct {
	NodeID     uint64
	TypeID     uint32
	Flags      uint32
	ParentID   uint64
	Name       string
	StartUTF16 uint32
	EndUTF16   uint32
	StartByte  uint32
	EndByte    uint32
}

// ToLogicalNodes 前序扁平化 TOML 树，并为每个节点分配结构路径稳定 nodeId。
// 同名同类型的兄弟用序号消歧，因此节点在兄弟中的位置不变则 ID 不变。
func (t *ParseTree) ToLogicalNodes() []LogicalNode {
	if t == nil || t.Root == nil {
		return nil
	}
	src := t.Src
	rootID := stableID("/toml-file")
	out := make([]LogicalNode, 0, 64)
	// 每个父节点下 (typeId,name) -> 已出现次数，用于消歧。
	ordinals := make(map[uint64]map[string]int)

	var walk func(n *Node, id uint64, parentID uint64)
	walk = func(n *Node, id uint64, parentID uint64) {
		typeID := typeIDOf(n.Type)
		name := ""
		flags := uint32(0)
		if !isCompositeType(n.Type) {
			flags |= flagLeaf
		}
		if n.Text != "" {
			name = n.Text
			flags |= flagNamed
		}
		out = append(out, LogicalNode{
			NodeID: id, TypeID: typeID, Flags: flags, ParentID: parentID,
			Name: name,
			StartUTF16: uint32(n.StartUTF16), EndUTF16: uint32(n.EndUTF16),
			StartByte: utf16ToByte(src, uint32(n.StartUTF16)),
			EndByte:   utf16ToByte(src, uint32(n.EndUTF16)),
		})
		if ordinals[id] == nil {
			ordinals[id] = make(map[string]int)
		}
		for _, c := range n.Children {
			ct := typeIDOf(c.Type)
			cname := ""
			if c.Text != "" {
				cname = c.Text
			}
			key := strconv.FormatUint(uint64(ct), 10) + ":" + cname
			ord := ordinals[id][key]
			ordinals[id][key] = ord + 1
			cid := stableID(childPath(strconv.FormatUint(id, 10), ct, cname, ord))
			walk(c, cid, id)
		}
	}
	walk(t.Root, rootID, 0)
	return out
}

// BuildSnapshotBytes 把 TOML 源码解析成 Snapshot 字节。
// 与 toy/simplelang/tsgo 走同一份 Snapshot ABI，产物可直接喂给 semantic.NewLocalTreeView。
func BuildSnapshotBytes(src string, snapshotID, documentID, version uint64) ([]byte, error) {
	parsed := Parse(src)
	ln := parsed.ToLogicalNodes()
	if len(ln) == 0 {
		return nil, fmt.Errorf("toml: empty parse tree")
	}
	nodes := make([]snapshot.LogicalNode, 0, len(ln))
	for _, n := range ln {
		nodes = append(nodes, snapshot.LogicalNode{
			NodeID: n.NodeID, TypeID: n.TypeID, Flags: n.Flags, ParentID: n.ParentID,
			Name: n.Name,
			StartByte: n.StartByte, EndByte: n.EndByte,
			StartUTF16: n.StartUTF16, EndUTF16: n.EndUTF16, ExplicitUTF16: true,
		})
	}
	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: documentID, DocumentID: documentID, TreeID: documentID,
		SnapshotID: snapshotID, DocumentVersion: version,
		SourceText: src, Nodes: nodes,
		LanguageID: LanguageIDTOML, ParserVersion: ParserVersionTOML,
	})
	if err != nil {
		return nil, fmt.Errorf("toml: build snapshot: %w", err)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		return nil, fmt.Errorf("toml: sanity check: %w", err)
	}
	return data, nil
}
