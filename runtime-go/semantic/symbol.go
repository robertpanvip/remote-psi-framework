// Package semantic 基于玩具语言的解析树构建符号表，提供 Resolve / FindUsages / Rename。
//
// 玩具语言语义（仅用于验证 RPC 机制，非真实语言）：
//   - 定义：函数名节点、参数节点（均为命名节点）。
//   - 引用：函数体内 return 后的标识符节点，按名称解析到参数或函数名。
//   - Rename：把一个定义的所有同名引用生成 TextEdit（UTF-16 区间）。
//
// 所有查询结果携带 snapshotId + documentVersion，供 Java 侧丢弃过期结果。
package semantic

import (
	"fmt"
	"strings"

	"remote-psi/runtime-go/document"
	"remote-psi/runtime-go/tree"
)

// SymbolKind: 1=定义(函数/参数), 2=引用(标识符)
const (
	KindDefinition = 1
	KindReference  = 2
)

// SemanticRole 是语义高亮的角色分类（对齐 LSP SemanticTokenTypes 的子集）。
// 1=函数, 2=参数, 3=变量(引用)。词法级关键字/数字/括号由 SyntaxHighlighter 负责，
// 这里只标记需要语义信息才能区分的符号。
const (
	RoleFunction  = 1
	RoleParameter = 2
	RoleVariable  = 3
)

// SemanticToken 是一个语义高亮区间（UTF-16 code unit）。
type SemanticToken struct {
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
	Role       int    `json:"role"`
	Name       string `json:"name,omitempty"`
}

// Symbol 是一个可解析的符号。
type Symbol struct {
	NodeID      uint64
	Name        string
	Kind        int
	Role        int // 语义高亮角色（RoleFunction/RoleParameter/RoleVariable）
	ParentID    uint64
	StartUtf16  uint32
	EndUtf16    uint32
}

// TextEdit 与 document.TextEdit 对齐（UTF-16 区间）。
type TextEdit struct {
	StartUtf16  uint32 `json:"startUtf16"`
	EndUtf16    uint32 `json:"endUtf16"`
	Replacement string `json:"replacement"`
}

// Table 是一份 Snapshot 对应的符号表。
type Table struct {
	snapshotID     uint64
	documentVersion uint64
	symbols        []Symbol
	byID           map[uint64]int
	defsByName     map[string][]int
	refsByName     map[string][]int
}

// Build 从解析结果与源码构建符号表。
func Build(parsed *tree.ParseResult, snapshotID, documentVersion uint64) (*Table, error) {
	t := &Table{
		snapshotID: snapshotID, documentVersion: documentVersion,
		byID: make(map[uint64]int),
		defsByName: make(map[string][]int), refsByName: make(map[string][]int),
	}
	for _, n := range parsed.Nodes {
		if n.Name == "" {
			continue
		}
		kind := 0
		role := 0
		// 函数/参数 = 定义；标识符 = 引用。
		// 注意：参数节点的 TypeID 是 TypeParam，标识符是 TypeIdentifier。
		if n.TypeID == tree.TypeFunction || n.TypeID == tree.TypeParam {
			kind = KindDefinition
			if n.TypeID == tree.TypeFunction {
				role = RoleFunction
			} else {
				role = RoleParameter
			}
		} else if n.TypeID == tree.TypeIdentifier {
			kind = KindReference
			role = RoleVariable
		}
		if kind == 0 {
			continue
		}
		// 精确定位"名称"的字节范围：参数/引用节点的范围就是名称本身；
		// 但函数节点覆盖整个函数体（0..end），需在范围内搜索函数名首次出现位置，
		// 否则 RENAME 会替换整个函数体（实测发现并修复的真实 bug）。
		nameStartByte, nameEndByte := int(n.StartByte), int(n.EndByte)
		if parsed.Source[nameStartByte:nameEndByte] != n.Name {
			rel := strings.Index(parsed.Source[nameStartByte:nameEndByte], n.Name)
			if rel < 0 {
				return nil, fmt.Errorf("name %q not found within node range", n.Name)
			}
			nameStartByte = nameStartByte + rel
			nameEndByte = nameStartByte + len(n.Name)
		}
		su, err := document.ByteToUtf16(parsed.Source, nameStartByte)
		if err != nil {
			return nil, fmt.Errorf("symbol %q start: %w", n.Name, err)
		}
		eu, err := document.ByteToUtf16(parsed.Source, nameEndByte)
		if err != nil {
			return nil, fmt.Errorf("symbol %q end: %w", n.Name, err)
		}
		idx := len(t.symbols)
		t.symbols = append(t.symbols, Symbol{
			NodeID: n.NodeID, Name: n.Name, Kind: kind, Role: role, ParentID: n.ParentID,
			StartUtf16: su, EndUtf16: eu,
		})
		t.byID[n.NodeID] = idx
		if kind == KindDefinition {
			t.defsByName[n.Name] = append(t.defsByName[n.Name], idx)
		} else {
			t.refsByName[n.Name] = append(t.refsByName[n.Name], idx)
		}
	}
	return t, nil
}

// Resolve 把引用节点解析为定义节点 nodeId；无匹配返回 0。
func (t *Table) Resolve(refNodeID uint64) uint64 {
	idx, ok := t.byID[refNodeID]
	if !ok || t.symbols[idx].Kind != KindReference {
		return 0
	}
	name := t.symbols[idx].Name
	defs := t.defsByName[name]
	if len(defs) == 0 {
		return 0
	}
	// 优先解析到同一父链上的参数（最近定义）；简化：取第一个定义。
	return t.symbols[defs[0]].NodeID
}

// FindUsages 返回引用某定义的所有引用节点 nodeId。
func (t *Table) FindUsages(defNodeID uint64) []uint64 {
	idx, ok := t.byID[defNodeID]
	if !ok || t.symbols[idx].Kind != KindDefinition {
		return nil
	}
	name := t.symbols[idx].Name
	out := make([]uint64, 0)
	for _, ri := range t.refsByName[name] {
		out = append(out, t.symbols[ri].NodeID)
	}
	return out
}

// Rename 为定义的所有引用（含定义自身）生成 TextEdit。
func (t *Table) Rename(defNodeID uint64, newName string) ([]TextEdit, error) {
	idx, ok := t.byID[defNodeID]
	if !ok || t.symbols[idx].Kind != KindDefinition {
		return nil, fmt.Errorf("definition node %d not found", defNodeID)
	}
	name := t.symbols[idx].Name
	edits := make([]TextEdit, 0)
	// 定义自身
	d := t.symbols[idx]
	edits = append(edits, TextEdit{d.StartUtf16, d.EndUtf16, newName})
	// 所有引用
	for _, ri := range t.refsByName[name] {
		r := t.symbols[ri]
		edits = append(edits, TextEdit{r.StartUtf16, r.EndUtf16, newName})
	}
	return edits, nil
}

// Symbols 返回全部符号（供客户端/测试枚举 nodeId）。
func (t *Table) Symbols() []Symbol {
	return append([]Symbol(nil), t.symbols...)
}

// SemanticTokens 返回全部语义高亮区间（供 IDE 语义着色消费）。
// 每个符号的 UTF-16 区间 + 语义角色；词法高亮由 SyntaxHighlighter 另行负责。
func (t *Table) SemanticTokens() []SemanticToken {
	out := make([]SemanticToken, 0, len(t.symbols))
	for _, s := range t.symbols {
		out = append(out, SemanticToken{
			StartUtf16: s.StartUtf16, EndUtf16: s.EndUtf16,
			Role: s.Role, Name: s.Name,
		})
	}
	return out
}

func (t *Table) SnapshotID() uint64 { return t.snapshotID }
func (t *Table) DocumentVersion() uint64 { return t.documentVersion }

// SnapshotIDFromSource 辅助：从源码判断（测试用）。
func HasName(src, name string) bool { return strings.Contains(src, name) }
