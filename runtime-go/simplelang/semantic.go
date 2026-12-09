package simplelang

// simplelang 的 Go 侧语义层：在结构层（ParseTree/Snapshot）之上物化引用精确边。
//
// 语义来源与 Kotlin 侧 SemanticEcosystemTest / SemanticUtil 完全一致（官方 Simple
// Language 教程语义）：VALUE 叶子引用【同文件中同名 KEY 的 PROPERTY 声明】。
//   - 定义：PROPERTY 的子 KEY 节点（名称即 KEY 文本）
//   - 引用：VALUE 叶子节点（名称即 VALUE 文本）
//   - 绑定：Build 期一次性把每个 VALUE 连到同名 PROPERTY 的 KEY，生成 ref→def / def→refs
//     精确边；运行时 Resolve/FindUsages 只查边，不做按名字的全局扫描。
//
// 关键：符号的 nodeId 复用 ToLogicalNodes() 的结构路径稳定 ID——与 Snapshot 的
// NodeRecord.NodeID 同源，因此 byId 查询能命中同一节点。
//
// 高亮角色对齐 RemoteSemanticHighlightAnnotator：1=function 2=parameter 3=variable。
// 这里 PROPERTY 的 KEY 用 RoleParameter(2)（被定义的名字），VALUE 用 RoleVariable(3)（引用）。

import (
	"fmt"

	"remote-psi/runtime-go/semantic"
)

// BuildSymbols 从源码构建 Simple Language 的 Go 符号表。
// snapshotID/documentVersion 与同批 BuildSnapshotBytes 一致，供消费方丢弃过期结果。
func BuildSymbols(src string, snapshotID, documentVersion uint64) (*semantic.Table, error) {
	parsed := Parse(src)
	ln := parsed.ToLogicalNodes()
	if len(ln) == 0 {
		return nil, fmt.Errorf("simplelang: empty parse tree")
	}

	// 前序遍历 Node 树，与 ToLogicalNodes 同序，建立 Node ↔ LogicalNode 映射。
	flat := flatten(parsed.Root)
	if len(flat) != len(ln) {
		return nil, fmt.Errorf("simplelang: flatten/logical length mismatch %d/%d", len(flat), len(ln))
	}

	// 逐节点校验 elementType 映射，防止两处遍历顺序漂移导致 nodeId 错配。
	for i := range flat {
		if typeIDOf(flat[i].Type) != ln[i].TypeID {
			return nil, fmt.Errorf("simplelang: node %d type mismatch %s/%d", i, flat[i].Type, ln[i].TypeID)
		}
	}

	symbols := make([]semantic.Symbol, 0, 16)
	refToDef := make(map[uint64]uint64)
	defToRefs := make(map[uint64][]uint64)

	// nameToDefID：KEY 文本 → 定义 nodeId（PROPERTY 的 nodeId）。
	// 与 Kotlin resolveValue 一致：取文件中第一个同名 KEY 的 PROPERTY。
	nameToDefID := make(map[string]uint64)

	// 第一遍：识别定义（PROPERTY 的子 KEY）。
	for i, n := range flat {
		if n.Type != EProperty {
			continue
		}
		key := firstChildOfType(n, EKey)
		if key == nil || key.Text == "" {
			continue
		}
		defID := ln[i].NodeID
		if _, exists := nameToDefID[key.Text]; exists {
			continue // 与 PsiTreeUtil 顺序一致：同名只取首个
		}
		nameToDefID[key.Text] = defID
		// KEY 子节点的 UTF-16 区间即"名称"区间。
		keyLogical := logicalForChild(flat, ln, key)
		if keyLogical == nil {
			return nil, fmt.Errorf("simplelang: KEY child of PROPERTY %d not in logical nodes", defID)
		}
		symbols = append(symbols, semantic.Symbol{
			NodeID: defID, Name: key.Text, Kind: semantic.KindDefinition,
			Role: semantic.RoleParameter, ParentID: ln[i].ParentID,
			StartUtf16: uint32(keyLogical.StartUTF16), EndUtf16: uint32(keyLogical.EndUTF16),
		})
	}

	// 第二遍：识别引用（VALUE），物化 VALUE → 同名 PROPERTY 的 KEY 的精确边。
	for i, n := range flat {
		if n.Type != EValue || n.Text == "" {
			continue
		}
		refID := ln[i].NodeID
		symbols = append(symbols, semantic.Symbol{
			NodeID: refID, Name: n.Text, Kind: semantic.KindReference,
			Role: semantic.RoleVariable, ParentID: ln[i].ParentID,
			StartUtf16: uint32(n.StartUTF16), EndUtf16: uint32(n.EndUTF16),
		})
		defID, ok := nameToDefID[n.Text]
		if !ok {
			continue // 未解析（如 qux）：无精确边，与 Kotlin resolve()==null 一致
		}
		refToDef[refID] = defID
		defToRefs[defID] = append(defToRefs[defID], refID)
	}

	return semantic.NewTable(snapshotID, documentVersion, symbols, refToDef, defToRefs), nil
}

// flatten 按前序遍历收集节点，顺序与 ToLogicalNodes 的 walk 完全一致。
func flatten(root *Node) []*Node {
	if root == nil {
		return nil
	}
	out := make([]*Node, 0, 32)
	var walk func(n *Node)
	walk = func(n *Node) {
		out = append(out, n)
		for _, c := range n.Children {
			walk(c)
		}
	}
	walk(root)
	return out
}

// firstChildOfType 返回 n 下第一个指定 elementType 的子节点。
func firstChildOfType(n *Node, t ElementType) *Node {
	for _, c := range n.Children {
		if c.Type == t {
			return c
		}
	}
	return nil
}

// logicalForChild 在 flat/ln 并行数组中找到 child 对应的 LogicalNode。
func logicalForChild(flat []*Node, ln []LogicalNode, child *Node) *LogicalNode {
	for i := range flat {
		if flat[i] == child {
			return &ln[i]
		}
	}
	return nil
}
