package simplelang

// 本文件把 Go 移植版 Simple Language 的 PSI 树（*ParseTree）桥接成 Snapshot 字节，
// 使其能接入运行时的 byId 本地对象树链路（semantic.NewLocalTreeView）。
//
// 职责边界：
//   - 这里只做「结构 + 稳定身份」投影：nodeId、typeId、父子关系、UTF-16 区间、name。
//   - 语义（resolve/references）不在这里——属性语言的一轮接入只做结构层，见 docs/17 §18。
//   - 不改 parser.go / lexer.go 的任何现有行为，IDEA parity 测试不受影响。

import (
	"fmt"
	"hash/fnv"
	"strconv"
	"unicode/utf8"

	"remote-psi/runtime-go/snapshot"
)

// LanguageIDSimple 是 Simple Language 在 ABI v2 Header 中的身份。
// 1=toy、2=tsgo，这里分配 3。
const LanguageIDSimple uint32 = 3

const ParserVersionSimple uint32 = 1

// 语言内局部 typeId（仅在本语言 languageId 内有意义）。
// 按 ElementType 稳定映射；composite 与 token 分开编号，便于消费方按 (languageId,typeId) 分派。
const (
	TypeFile uint32 = iota + 1
	TypeProperty
	TypeComment
	TypeCRLF
	TypeKey
	TypeSeparator
	TypeValue
	TypeWhitespace
	TypeBadCharacter
	TypeErrorElement
)

func typeIDOf(e ElementType) uint32 {
	switch e {
	case EFile:
		return TypeFile
	case EProperty:
		return TypeProperty
	case EComment:
		return TypeComment
	case ECRLF:
		return TypeCRLF
	case EKey:
		return TypeKey
	case ESeparator:
		return TypeSeparator
	case EValue:
		return TypeValue
	case EWhitespace:
		return TypeWhitespace
	case EBadCharacter:
		return TypeBadCharacter
	case EErrorElem:
		return TypeErrorElement
	default:
		return 0
	}
}

func isLeafType(e ElementType) bool {
	switch e {
	case EFile, EProperty, EErrorElem:
		return false
	default:
		return true
	}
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

// LogicalNode 是桥接层与 Snapshot.Builder 之间的形状对齐结构（避免依赖具体 Snapshot 包字段顺序）。
type LogicalNode struct {
	NodeID    uint64
	TypeID    uint32
	Flags     uint32
	ParentID  uint64
	Name      string
	StartUTF16 uint32
	EndUTF16   uint32
	StartByte  uint32
	EndByte    uint32
}

// ToLogicalNodes 前序扁平化 PSI 树，并为每个节点分配结构路径稳定 nodeId。
// 同名同类型的兄弟用序号消歧，因此节点在兄弟中的位置不变则 ID 不变。
func (t *ParseTree) ToLogicalNodes() []LogicalNode {
	if t == nil || t.Root == nil {
		return nil
	}
	src := t.Src
	rootID := stableID("/simple-file")
	out := make([]LogicalNode, 0, 32)
	// 每个父节点下 (typeId,name) -> 已出现次数，用于消歧。
	ordinals := make(map[uint64]map[string]int)

	var walk func(n *Node, id uint64, parentID uint64)
	walk = func(n *Node, id uint64, parentID uint64) {
		typeID := typeIDOf(n.Type)
		name := ""
		flags := uint32(0)
		if isLeafType(n.Type) {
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

// BuildSnapshotBytes 把 Simple Language 源码解析成 Snapshot 字节。
// 与 toy/tsgo 走同一份 Snapshot ABI，产物可直接喂给 semantic.NewLocalTreeView。
func BuildSnapshotBytes(src string, snapshotID, documentID, version uint64) ([]byte, error) {
	parsed := Parse(src)
	ln := parsed.ToLogicalNodes()
	if len(ln) == 0 {
		return nil, fmt.Errorf("simplelang: empty parse tree")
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
		LanguageID: LanguageIDSimple, ParserVersion: ParserVersionSimple,
	})
	if err != nil {
		return nil, fmt.Errorf("simplelang: build snapshot: %w", err)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		return nil, fmt.Errorf("simplelang: sanity check: %w", err)
	}
	return data, nil
}
