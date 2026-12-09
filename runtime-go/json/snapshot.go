package json

// 本文件把 Go 移植版 JSON 树（*ParseTree，逐节点对照 IDEA 2026.2 官方
// com.intellij.modules.json 插件、19 用例逐字节 parity）桥接成 Snapshot 字节，
// 使其能接入运行时的 byId 本地对象树链路（semantic.NewLocalTreeView）。
//
// 职责边界（与 simplelang/tsgo/toml 桥接一致）：
//   - 只做「结构 + 稳定身份」投影：nodeId、typeId、父子关系、UTF-16 区间、name。
//   - 语义（resolve/references）不在这里——JSON 是数据语言，本轮只做结构层接入
//     （docs/22）。
//   - 不改 parser.go / lexer.go 的任何现有行为，IDEA parity 测试不受影响。

import (
	"fmt"
	"hash/fnv"
	"strconv"

	"remote-psi/runtime-go/snapshot"
)

// LanguageIDJSON 是 JSON 在 ABI v2 Header 中的身份。
// 1=toy、2=tsgo、3=simplelang、4=toml，这里分配 5。
const LanguageIDJSON uint32 = 5

const ParserVersionJSON uint32 = 1

// 语言内局部 typeId（仅在本语言 languageId 内有意义）。
// 按 ElementType 稳定映射；复合节点与 token 分开编号，
// 消费方按 (languageId=5, typeId) 分派，不与其他语言复用。
const (
	// 复合节点（PSI composite）
	TypeFile uint32 = iota + 1
	TypeObject
	TypeArray
	TypeProperty
	TypeStringLiteral
	TypeNumberLiteral
	TypeBooleanLiteral
	TypeNullLiteral
	TypeReferenceExpression
	TypeErrorElement

	// token（官方 JsonElementTypes token 部分）
	TypeDoubleQuotedString
	TypeSingleQuotedString
	TypeNumber
	TypeIdentifier
	TypeTrue
	TypeFalse
	TypeNull
	TypeLineComment
	TypeBlockComment
	TypeWhitespace

	// 标点 token（toString 即符号本身）
	TypeLCurly
	TypeRCurly
	TypeLBrack
	TypeRBrack
	TypeColon
	TypeComma
)

func typeIDOf(e ElementType) uint32 {
	switch e {
	case EFile:
		return TypeFile
	case EObject:
		return TypeObject
	case EArray:
		return TypeArray
	case EProperty:
		return TypeProperty
	case EStringLit:
		return TypeStringLiteral
	case ENumberLit:
		return TypeNumberLiteral
	case EBoolLit:
		return TypeBooleanLiteral
	case ENullLit:
		return TypeNullLiteral
	case EReference:
		return TypeReferenceExpression
	case EErrorElem:
		return TypeErrorElement
	case EDoubleStr:
		return TypeDoubleQuotedString
	case ESingleStr:
		return TypeSingleQuotedString
	case ENumber:
		return TypeNumber
	case EIdentifier:
		return TypeIdentifier
	case ETrue:
		return TypeTrue
	case EFalse:
		return TypeFalse
	case ENull:
		return TypeNull
	case ELineComment:
		return TypeLineComment
	case EBlockComment:
		return TypeBlockComment
	case EWhitespace:
		return TypeWhitespace
	case ELCurly:
		return TypeLCurly
	case ERCurly:
		return TypeRCurly
	case ELBrack:
		return TypeLBrack
	case ERBrack:
		return TypeRBrack
	case EColon:
		return TypeColon
	case EComma:
		return TypeComma
	default:
		return 0
	}
}

// isCompositeType 列出所有可能带 children 的复合节点；其余为 leaf token。
// ERROR_ELEMENT 在错误恢复时可能含子节点，按复合处理。
func isCompositeType(e ElementType) bool {
	switch e {
	case EFile, EObject, EArray, EProperty, EStringLit, ENumberLit,
		EBoolLit, ENullLit, EReference, EErrorElem:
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

// ToLogicalNodes 前序扁平化 JSON 树，并为每个节点分配结构路径稳定 nodeId。
// 同名同类型的兄弟用序号消歧，因此节点在兄弟中的位置不变则 ID 不变。
func (t *ParseTree) ToLogicalNodes() []LogicalNode {
	if t == nil || t.Root == nil {
		return nil
	}
	rootID := stableID("/json-file")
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
			StartUTF16: uint32(n.StartU16), EndUTF16: uint32(n.EndU16),
			StartByte: uint32(n.StartByte), EndByte: uint32(n.EndByte),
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

// BuildSnapshotBytes 把 JSON 源码解析成 Snapshot 字节。
// 与 toy/simplelang/tsgo/toml 走同一份 Snapshot ABI，产物可直接喂给 semantic.NewLocalTreeView。
func BuildSnapshotBytes(src string, snapshotID, documentID, version uint64) ([]byte, error) {
	parsed := Parse(src)
	ln := parsed.ToLogicalNodes()
	if len(ln) == 0 {
		return nil, fmt.Errorf("json: empty parse tree")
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
		LanguageID: LanguageIDJSON, ParserVersion: ParserVersionJSON,
	})
	if err != nil {
		return nil, fmt.Errorf("json: build snapshot: %w", err)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		return nil, fmt.Errorf("json: sanity check: %w", err)
	}
	return data, nil
}
