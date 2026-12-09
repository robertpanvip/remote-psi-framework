// Package semantic 基于玩具语言的解析树构建符号表，提供 Resolve / FindUsages / Rename。
//
// 玩具语言语义（仅用于验证 RPC 机制，非真实语言）：
//   - 定义：函数名节点、参数节点（均为命名节点）。
//   - 引用：函数体内 return 后的标识符节点，在【所属函数的词法作用域】内解析。
//   - 绑定是精确边（ref→def），不是按名字全局匹配：两个函数各有参数 a 时，
//     各自的 return a 绑定到各自函数的 a，绝不串。
//   - Rename：把绑定到某定义的所有引用（含定义自身）生成 TextEdit（UTF-16 区间）。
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
//
// 引用关系是一次性物化的【精确边】，不是按名字的运行时匹配：
//   - refToDef: 引用 nodeId → 定义 nodeId（Resolve 直接查表，O(1)）
//   - defToRefs: 定义 nodeId → 引用 nodeId[]（FindUsages/Rename 直接查表）
//
// 边在 Build 时沿 AST 的 parent 链做词法作用域解析得到，同名不同作用域互不干扰。
type Table struct {
	snapshotID      uint64
	documentVersion uint64
	symbols         []Symbol
	byID            map[uint64]int
	refToDef        map[uint64]uint64   // 引用 → 定义（精确，非按名字）
	defToRefs       map[uint64][]uint64 // 定义 → 引用列表（精确）
}

// NewTable 从外部语言已物化的符号与精确边构造符号表。
// 供非 toy 语言（如 simplelang）注入自己的符号集：nodeId 必须与其 Snapshot 的
// NodeRecord.NodeID 一致，edges 必须是 Build 期物化的精确边（非运行时按名字匹配）。
// byID 索引在此一次性建立，Resolve/FindUsages/Rename/SemanticTokens 全部复用同一查询逻辑。
func NewTable(snapshotID, documentVersion uint64, symbols []Symbol, refToDef map[uint64]uint64, defToRefs map[uint64][]uint64) *Table {
	t := &Table{
		snapshotID: snapshotID, documentVersion: documentVersion,
		symbols:   append([]Symbol(nil), symbols...),
		byID:      make(map[uint64]int, len(symbols)),
		refToDef:  make(map[uint64]uint64, len(refToDef)),
		defToRefs: make(map[uint64][]uint64, len(defToRefs)),
	}
	for i, s := range t.symbols {
		t.byID[s.NodeID] = i
	}
	for k, v := range refToDef {
		t.refToDef[k] = v
	}
	for k, v := range defToRefs {
		t.defToRefs[k] = append([]uint64(nil), v...)
	}
	return t
}

// Build 从解析结果与源码构建符号表。
//
// 两遍：
//  1. 识别定义（Function/Param）与引用（Identifier），定位名称 UTF-16 区间，建 byID。
//  2. 对每个引用，沿 parent 链找到所属 Function，在该函数的 Param 作用域内按名字
//     精确匹配；未匹配到参数则回退到同名函数名；仍无匹配视为未解析（无边）。
//
// 关键：候选集被【所属函数】限定，因此同名参数/函数在不同作用域不会互相串。
func Build(parsed *tree.ParseResult, snapshotID, documentVersion uint64) (*Table, error) {
	t := &Table{
		snapshotID: snapshotID, documentVersion: documentVersion,
		byID:      make(map[uint64]int),
		refToDef:  make(map[uint64]uint64),
		defToRefs: make(map[uint64][]uint64),
	}

	// 完整节点索引（含 ParamList/Block/Return 等非符号节点），用于沿 parent 链回溯。
	indexByID := make(map[uint64]int, len(parsed.Nodes))
	for i := range parsed.Nodes {
		indexByID[parsed.Nodes[i].NodeID] = i
	}

	// 第一遍：符号识别 + 名称 UTF-16 区间定位 + byID。
	for _, n := range parsed.Nodes {
		if n.Name == "" {
			continue
		}
		kind, role := 0, 0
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
		// 函数节点覆盖整个函数体，需在范围内搜索函数名首次出现位置，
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
	}

	// enclosingFunction：沿 parent 链向上找最近的 Function 节点 index。
	// 防御性限制步数，避免异常 parent 环导致死循环。
	enclosingFunction := func(idx int) (int, bool) {
		cur := parsed.Nodes[idx]
		for steps := 0; steps < len(parsed.Nodes) && cur.ParentID != 0; steps++ {
			pi, ok := indexByID[cur.ParentID]
			if !ok {
				break
			}
			cur = parsed.Nodes[pi]
			if cur.TypeID == tree.TypeFunction {
				return pi, true
			}
		}
		return 0, false
	}

	// 第二遍：按所属函数收集候选定义，做精确绑定。
	paramsByFunc := make(map[int][]int)  // funcNodeIndex → 该函数 Param 的 symbol index
	funcSymbolByNode := make(map[int]int) // funcNodeIndex → 函数自身 symbol index
	for i, n := range parsed.Nodes {
		si, isSymbol := t.byID[n.NodeID]
		if !isSymbol {
			continue
		}
		fi, found := enclosingFunction(i)
		if !found {
			continue
		}
		if n.TypeID == tree.TypeParam {
			paramsByFunc[fi] = append(paramsByFunc[fi], si)
		}
	}
	for i, n := range parsed.Nodes {
		if n.TypeID == tree.TypeFunction {
			if si, ok := t.byID[n.NodeID]; ok {
				funcSymbolByNode[i] = si
			}
		}
	}

	for i, n := range parsed.Nodes {
		if n.TypeID != tree.TypeIdentifier || n.Name == "" {
			continue
		}
		si, ok := t.byID[n.NodeID]
		if !ok || t.symbols[si].Kind != KindReference {
			continue
		}
		fi, found := enclosingFunction(i)
		if !found {
			continue // 函数外引用：玩具语言不存在，视为未解析
		}
		// 候选集限定在本函数：先找同名参数，再回退到同名函数名。
		defSI := -1
		for _, psi := range paramsByFunc[fi] {
			if t.symbols[psi].Name == n.Name {
				defSI = psi
				break
			}
		}
		if defSI < 0 {
			if fsi, ok := funcSymbolByNode[fi]; ok && t.symbols[fsi].Name == n.Name {
				defSI = fsi
			}
		}
		if defSI < 0 {
			continue // 未解析：无精确边
		}
		defID := t.symbols[defSI].NodeID
		refID := n.NodeID
		t.refToDef[refID] = defID
		t.defToRefs[defID] = append(t.defToRefs[defID], refID)
	}

	return t, nil
}

// Resolve 把引用节点精确解析为定义节点 nodeId；未解析/非引用返回 0。
// 直接查物化边，不做任何按名字的运行时匹配。
func (t *Table) Resolve(refNodeID uint64) uint64 {
	return t.refToDef[refNodeID]
}

// FindUsages 返回绑定到该定义的所有引用节点 nodeId（精确边反查）。
func (t *Table) FindUsages(defNodeID uint64) []uint64 {
	refs := t.defToRefs[defNodeID]
	return append([]uint64(nil), refs...)
}

// Rename 为绑定到该定义的所有引用（含定义自身）生成 TextEdit。
// 只改绑定到本定义的引用——同名但属于其他作用域的引用不受影响。
func (t *Table) Rename(defNodeID uint64, newName string) ([]TextEdit, error) {
	idx, ok := t.byID[defNodeID]
	if !ok || t.symbols[idx].Kind != KindDefinition {
		return nil, fmt.Errorf("definition node %d not found", defNodeID)
	}
	d := t.symbols[idx]
	edits := make([]TextEdit, 0, 1+len(t.defToRefs[defNodeID]))
	edits = append(edits, TextEdit{d.StartUtf16, d.EndUtf16, newName})
	for _, rid := range t.defToRefs[defNodeID] {
		r := t.symbols[t.byID[rid]]
		edits = append(edits, TextEdit{r.StartUtf16, r.EndUtf16, newName})
	}
	return edits, nil
}

// Symbols 返回全部符号（供客户端/测试枚举 nodeId）。
func (t *Table) Symbols() []Symbol {
	return append([]Symbol(nil), t.symbols...)
}

// SymbolByID 按 nodeId 取符号，O(1)。不存在返回 ok=false。
// 供 byId 架构的服务端（如 GX）按节点回答 hover/definition 的 UTF-16 区间。
func (t *Table) SymbolByID(nodeID uint64) (Symbol, bool) {
	idx, ok := t.byID[nodeID]
	if !ok {
		return Symbol{}, false
	}
	return t.symbols[idx], true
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
