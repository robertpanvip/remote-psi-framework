package gx

import (
	"fmt"

	gxcore "github.com/robertpanvip/gox-core/pkg/gxcore"
	"remote-psi/runtime-go/semantic"
)

// BuildSymbols 把 GX 源码构建成 framework 语义表。
// 语义层复用 gox-core 的 compiler.Bind 词法作用域引擎（经 gxcore.Analyze），
// 物化精确边 refToDef/defToRefs——不是按名字的全局扫描。
//
// snapshotID/documentVersion 与同批 BuildSnapshotBytes 一致，供消费方丢弃过期结果。
func BuildSymbols(src string, snapshotID, documentVersion uint64) (*semantic.Table, error) {
	ast := gxcore.Parse(src)
	if ast == nil || ast.Size() == 0 {
		return nil, fmt.Errorf("gx: empty AST")
	}
	sema := gxcore.Analyze(ast)
	if sema == nil {
		return nil, fmt.Errorf("gx: empty semantics")
	}

	symbols := make([]semantic.Symbol, 0, len(sema.Symbols))
	for _, gs := range sema.Symbols {
		node := ast.NodeByID(gs.NodeID)
		parentID := uint64(0)
		if node != nil && node.Parent >= 0 {
			parentID = uint64(ast.Nodes[node.Parent].ID)
		}
		kind := semantic.KindDefinition
		if gs.Kind == gxcore.SymReference {
			kind = semantic.KindReference
		}
		symbols = append(symbols, semantic.Symbol{
			NodeID: uint64(gs.NodeID), Name: gs.Name, Kind: kind, Role: int(gs.Role),
			ParentID: parentID,
			StartUtf16: uint32(gs.StartUTF16), EndUtf16: uint32(gs.EndUTF16),
		})
	}

	// gxcore 的边是 map[NodeID]NodeID / map[NodeID][]NodeID，转成 framework 的 uint64 map。
	refToDef := make(map[uint64]uint64, len(sema.RefToDef))
	for r, d := range sema.RefToDef {
		refToDef[uint64(r)] = uint64(d)
	}
	defToRefs := make(map[uint64][]uint64, len(sema.DefToRefs))
	for d, refs := range sema.DefToRefs {
		list := make([]uint64, 0, len(refs))
		for _, r := range refs {
			list = append(list, uint64(r))
		}
		defToRefs[uint64(d)] = list
	}

	return semantic.NewTable(snapshotID, documentVersion, symbols, refToDef, defToRefs), nil
}
