// Package gx 把 gox-core 的统一 GX 核心（gxcore）桥接成本 framework 的
// Snapshot + 语义表，使 .gx 语言走通 byId 本地对象树链路（languageId=6）。
//
// 职责边界（与 simplelang/toml/json adapter 同款）：
//   - 结构层：gxcore.Parse → []snapshot.LogicalNode → snapshot.Build。
//   - 语义层：gxcore.Analyze → semantic.Table（精确边 refToDef/defToRefs）。
//   - 不改 gxcore 的任何行为；不改 framework 的 Snapshot ABI。
//   - nodeId 由 gxcore 用与 framework 相同的 FNV 结构路径算法生成，直接透传。
package gx

import (
	"fmt"
	"sort"

	gxcore "github.com/robertpanvip/gox-core/pkg/gxcore"
	"remote-psi/runtime-go/snapshot"
)

// LanguageIDGX 是 GX 在 ABI v2 Header 中的身份。
// 1=toy、2=tsgo、3=simplelang、4=TOML、5=JSON，这里分配 6。
const LanguageIDGX uint32 = 6

// ParserVersionGX 随 gxcore AST 结构变化递增，用于消费方失效缓存。
const ParserVersionGX uint32 = 1

// sourcePreorder 返回 GX AST 的"源码序前序"索引序列：从根 DFS，每个节点的
// 子节点按其【子树内最小叶子偏移】升序（tie-break 用最小叶子 End、Kind、Name）。
//
// 为什么按"最小叶子偏移"而非节点自身 Start：gxcore 把声明名锚点作为兄弟节点
// add（TYPE_DECL 的 IDENT 'Point'[59,64) 与 TYPE_SPEC[54,73) 同层；后者子树里的
// 字段在 [74,86)）。若按节点自身 Start 排序，TYPE_SPEC(54) 先于锚点(59)，
// 于是发射序 ...字段[74,86) → 锚点[59,64) 回退，PsiBuilder 丢一个节点，破坏
// Snapshot/PSI 数量一一对应的 ABI 契约（评审 P1-2）。按子树最小叶子偏移排序后，
// 锚点(59) < TYPE_SPEC 子树首叶(74)，发射序全局单调。
//
// nodeId 已在 gxcore 固化（FNV 结构路径），本函数只重排 Snapshot 节点表的物理
// 顺序，不改任何身份/语义边——LSP 侧继续用原 gxcore 查询，行为完全不变。
func sourcePreorder(ast *gxcore.AST) []int {
	n := ast.Size()
	out := make([]int, 0, n)
	if n == 0 {
		return out
	}
	// minLeaf[i] = 节点 i 子树内所有叶子的最小 Start（叶子自身即其 Start）。
	// gxcore 的 add 顺序保证子节点下标 > 父节点下标，倒序一遍即可自底算出。
	const maxInt = int(^uint(0) >> 1)
	minLeaf := make([]int, n)
	minLeafEnd := make([]int, n)
	for i := n - 1; i >= 0; i-- {
		nd := &ast.Nodes[i]
		if len(nd.Children) == 0 {
			minLeaf[i], minLeafEnd[i] = nd.Start, nd.End
			continue
		}
		m, me := maxInt, maxInt
		for _, c := range nd.Children {
			if c >= 0 && c < n {
				if minLeaf[c] < m {
					m = minLeaf[c]
				}
				if minLeafEnd[c] < me {
					me = minLeafEnd[c]
				}
			}
		}
		minLeaf[i], minLeafEnd[i] = m, me
	}
	seen := make([]bool, n)
	var walk func(int)
	walk = func(i int) {
		if i < 0 || i >= n || seen[i] {
			return
		}
		seen[i] = true
		out = append(out, i)
		kids := append([]int(nil), ast.Nodes[i].Children...)
		sort.SliceStable(kids, func(a, b int) bool {
			ia, ib := kids[a], kids[b]
			if minLeaf[ia] != minLeaf[ib] {
				return minLeaf[ia] < minLeaf[ib]
			}
			if minLeafEnd[ia] != minLeafEnd[ib] {
				return minLeafEnd[ia] < minLeafEnd[ib]
			}
			if ast.Nodes[ia].Kind != ast.Nodes[ib].Kind {
				return ast.Nodes[ia].Kind < ast.Nodes[ib].Kind
			}
			return ast.Nodes[ia].Name < ast.Nodes[ib].Name
		})
		for _, k := range kids {
			walk(k)
		}
	}
	walk(0) // Nodes[0] 恒为 FILE 根
	// 防御：gxcore 若有游离节点（Parent 合法但不在 Children 链上），补齐避免丢节点。
	if len(out) < n {
		for i := 0; i < n; i++ {
			if !seen[i] {
				out = append(out, i)
			}
		}
	}
	return out
}

// BuildSnapshotBytes 把 GX 源码解析成 framework Snapshot 字节。
// 产物可直接喂给 semantic.NewLocalTreeView，走结构 op 本地短路（零 IPC）。
func BuildSnapshotBytes(src string, snapshotID, documentID, version uint64) ([]byte, error) {
	ast := gxcore.Parse(src)
	if ast == nil || ast.Size() == 0 {
		return nil, fmt.Errorf("gx: empty AST")
	}
	nodes := make([]snapshot.LogicalNode, 0, ast.Size())
	// 关键：gxcore 的 add 顺序虽是"父先于子"，但某些声明的子节点并非源码序——
	// 例如方法声明先 add 名字锚点(offset 104)、再 add receiver(offset 94)，
	// TYPE_DECL 先 add 名字(offset 59)、再 add TYPE_SPEC(offset 54)。直接按
	// ast.Nodes 顺序发 token 会让 PsiBuilder 的区间回退(104→94)从而丢节点，
	// 破坏 Snapshot/PSI 节点数一一对应的 ABI 契约(评审 P1-2)。
	// 这里改用【源码序前序】：根开始的 DFS，每个节点的子节点按子树最小叶子偏移
	// 排序（见 sourcePreorder）。nodeId/语义边全部由 gxcore 预计算并透传，重排
	// 不改变身份与语义，只修正 Snapshot 节点表的物理顺序使其与 PSI 前序同构。
	order := sourcePreorder(ast)
	// BUG-4：gxcore 的扁平锚点模型允许区间重叠——对函数调用 f(...) 会同时产出
	// NIdentExpr "f" [fStart, fEnd) 与 NCallExpr "f" [fStart, callEnd)，两者起点
	// 相同。Snapshot 若把二者都标为叶子，PsiBuilder 的 token 流要求叶子沿源码
	// 单调不重叠，起点相同的后一个叶子会被吞掉，导致 Snapshot 节点数 != PSI
	// 节点数（复杂 main.gx：67 vs 61），生产守卫抛异常、复杂 .gx 语义不可用。
	// 桥接层投影时把这类"覆盖型 childless 锚点"降为非叶子（改由 START/END 承载），
	// 既保留节点身份/nodeId 与语义边（gxcore AST 本身不变，语义查询照旧），又满足
	// PsiBuilder 的 token 单调性——从数据源对齐，不放宽任何守卫（评审 P1-2）。
	prevLeafEnd := -1
	for _, i := range order {
		n := &ast.Nodes[i]
		flags := uint32(0)
		if n.Named {
			flags |= 2 // flagNamed，与 framework 约定一致
		}
		if len(n.Children) == 0 {
			// 仅当该 childless 锚点不与前一个叶子 token 区间重叠时才标为叶子；
			// 覆盖型锚点（Start 落在前一叶子 [Start,End) 内）降级为复合节点。
			if n.Start >= prevLeafEnd {
				flags |= 1 // flagLeaf
				prevLeafEnd = n.End
			}
		}
		parentID := uint64(0)
		if n.Parent >= 0 {
			parentID = uint64(ast.Nodes[n.Parent].ID)
		}
		nodes = append(nodes, snapshot.LogicalNode{
			NodeID: uint64(n.ID), TypeID: uint32(n.Kind), Flags: flags,
			ParentID: parentID, Name: n.Name,
			StartByte: uint32(n.Start), EndByte: uint32(n.End),
			StartUTF16: uint32(n.StartUTF16), EndUTF16: uint32(n.EndUTF16),
			ExplicitUTF16: true,
		})
	}
	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: documentID, DocumentID: documentID, TreeID: documentID,
		SnapshotID: snapshotID, DocumentVersion: version,
		SourceText: src, Nodes: nodes,
		LanguageID: LanguageIDGX, ParserVersion: ParserVersionGX,
	})
	if err != nil {
		return nil, fmt.Errorf("gx: build snapshot: %w", err)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		return nil, fmt.Errorf("gx: snapshot sanity: %w", err)
	}
	return data, nil
}
