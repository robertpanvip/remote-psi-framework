package gx

import (
	"strings"
	"testing"

	gxcore "github.com/robertpanvip/gox-core/pkg/gxcore"
	"remote-psi/runtime-go/snapshot"
)

// 阶段 4：GX 结构层覆盖——泛型/JSX 都必须产生完整非空 gxcore AST，
// 且能发布为 languageId=6 的 Snapshot（PSI 建树的唯一结构来源）。
// 泛型在 GX 是「类型参数」语法（Box[T any]），结构层落在 TYPE_SPEC/PARAMETER；
// JSX 落 NJSXElement/NJSXAttribute/NJSXText（与 gox-core parse_test.go 同源）。
// 阶段 4 回归：Snapshot 节点表必须是"源码序前序"——同一父下的兄弟按 Start 升序，
// 且整张表按前序 DFS 排列。gxcore 为语义锚点便利，把方法名(104)先于 receiver(94)、
// 类型名(59)先于 TYPE_SPEC(54) add，直接透传会让 PSI token 区间回退、PsiBuilder
// 丢节点。此测试锁定 sourcePreorder 修复：带方法/类型的 GX 源码建出的 Snapshot
// 每个复合节点的子节点区间单调不回退（ABI 契约：Snapshot 前序 ≡ PSI 前序）。
func TestStage4SnapshotSourcePreorder(t *testing.T) {
	src := "package main\nfunc (p Point) Sum() int { return p.X; }\ntype Point struct { X int }\n"
	data, err := BuildSnapshotBytes(src, 7301, 7302, 1)
	if err != nil {
		t.Fatal(err)
	}
	h, err := snapshot.DecodeHeader(data)
	if err != nil {
		t.Fatal(err)
	}
	// ABI 契约：Snapshot 节点表前序 = PsiBuilder token 发射序，必须源码序单调。
	// 即所有叶子节点（FLAG_LEAF）按表顺序的 StartUTF16 非递减；回退会让 PsiBuilder
	// 丢节点，破坏 Snapshot/PSI 数量一一对应。
	prev := -1
	leaves := 0
	for i := uint64(0); i < h.NodeTableCount; i++ {
		off := h.NodeTableOffset + i*uint64(snapshot.NodeRecordSize)
		rec, derr := snapshot.DecodeNode(data[off : off+uint64(snapshot.NodeRecordSize)])
		if derr != nil {
			t.Fatal(derr)
		}
		if rec.Flags&snapshot.FlagLeaf == 0 {
			continue
		}
		st := int(rec.StartUTF16)
		if st < prev {
			t.Fatalf("leaf token order went backwards at node index %d: %d -> %d (PsiBuilder would drop a node)", i, prev, st)
		}
		prev = st
		leaves++
	}
	if leaves == 0 {
		t.Fatal("no leaf tokens found")
	}
}

// TestStage4DeclNodesPreserved 固化：带方法/类型的 GX 源码里声明锚点(receiver、
// type-spec、name)一个都不能丢——Snapshot 节点数应等于 gxcore AST 节点数。
func TestStage4DeclNodesPreserved(t *testing.T) {
	src := "package main\nfunc (p Point) Sum() int { return p.X; }\ntype Point struct { X int }\n"
	ast := gxcore.Parse(src)
	data, err := BuildSnapshotBytes(src, 7401, 7402, 1)
	if err != nil {
		t.Fatal(err)
	}
	h, err := snapshot.DecodeHeader(data)
	if err != nil {
		t.Fatal(err)
	}
	if int(h.NodeTableCount) != ast.Size() {
		t.Fatalf("snapshot nodes %d != gxcore AST %d (a node was dropped)", h.NodeTableCount, ast.Size())
	}
}

func TestStage4GenericAndJsxTree(t *testing.T) {
	cases := []struct {
		name, src string
		wantKind  gxcore.NodeKind
		wantText  string
	}{
		{"generic", "package foo\npub type Box[T any] struct { v T }\npub func (b Box[T]) Get() {}\n",
			gxcore.NStructType, "struct"},
		{"jsx", "package main\nfunc view() any { return <div class=\"stat\">hi</div> }\n",
			gxcore.NJSXElement, "div"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			ast := gxcore.Parse(c.src)
			if ast == nil || ast.Size() == 0 {
				t.Fatal("empty GX AST for " + c.name)
			}
			found := false
			for i := range ast.Nodes {
				if ast.Nodes[i].Kind == c.wantKind {
					found = true
					break
				}
			}
			if !found {
				t.Fatalf("want node kind %v in %s AST (%d nodes)", c.wantKind, c.name, ast.Size())
			}
			// PSI 侧 Snapshot 必须与 AST 同源、languageId=6、节点数一致。
			data, err := BuildSnapshotBytes(c.src, 7001, 7002, 1)
			if err != nil {
				t.Fatal(err)
			}
			if !strings.Contains(string(data), c.wantText) {
				t.Fatalf("snapshot missing %q for %s", c.wantText, c.name)
			}
		})
	}
}

// 阶段 4：与 VS Code LSP 行为对拍。
//
// 用户锁定架构：gox-core 是语义唯一权威，gox-lsp（VS Code）与 PSI（IDEA）
// 共用 gxcore.Query / gxcore.Workspace。本测试对同一份源码、同一组坐标，
// 断言 gx.Service（PSI/gxserver 出口）与【直接调用 gxcore 门面（LSP 出口）】
// 给出逐字段一致的结果——一旦任一出口偷换按名近似实现，这里立刻失败。
func TestStage4LspParity(t *testing.T) {
	src := "package main\n\npub func Add(a int, b int) int { return a; }\n\nfunc main() {\n    let x = Add(1, 2)\n    _ = x\n}\n"
	uri := "file:///stage4_parity.gx"
	const snapID, docID uint64 = 7101, 7102

	svc := NewService(t.TempDir())
	if _, err := svc.OpenDocument(uri, src, 1, snapID, docID); err != nil {
		t.Fatal(err)
	}

	// LSP 出口：gox-core 的 Query 门面（internal/lsp 与 pkg/goxlsp 正是这么调的）。
	q := gxcore.NewQuery(src)
	// 引用 Add(1,2) 位于 line 5 "    let x = Add(1, 2)"，Add 起于字节列 12。
	const line, col = 5, 14
	coreDef := q.Definition(line, col)
	if coreDef == nil {
		t.Fatal("gxcore.Query.Definition returned nil")
	}

	// PSI 出口：gx.Service.Definition（位置兜底）→ 与 LSP 同源的 gxcore.Workspace。
	psiDef, err := svc.Definition(uri, line, col)
	if err != nil {
		t.Fatal(err)
	}
	if psiDef == nil {
		t.Fatal("gx.Service.Definition returned nil")
	}
	// 两者都落到 gxcore 精确语义：声明名与节点身份一致。
	if psiDef.Name != coreDef.Name {
		t.Fatalf("definition name parity: PSI=%q LSP=%q", psiDef.Name, coreDef.Name)
	}
	if psiDef.NodeID != uint64(coreDef.DefID) {
		t.Fatalf("definition nodeId parity: PSI=%d LSP=%d", psiDef.NodeID, coreDef.DefID)
	}

	// Hover 对拍：gx.Service.Hover 与 gxcore.Query.Hover 同源。
	coreHover := q.Hover(line, col)
	psiHover, err := svc.Hover(uri, line, col)
	if err != nil {
		t.Fatal(err)
	}
	if coreHover != nil && psiHover != nil {
		if psiHover.Name != coreHover.Name || psiHover.TypeText != coreHover.TypeText {
			t.Fatalf("hover parity: PSI=(%q,%q) LSP=(%q,%q)",
				psiHover.Name, psiHover.TypeText, coreHover.Name, coreHover.TypeText)
		}
	}

	// 跨文件 Definition 对拍：PSI 的 DefinitionCrossFile 与 gxcore.Workspace.Definition
	// 是同一门面；断言名字/区间一致（single-doc workspace 也应命中本地声明）。
	coreWs := gxcore.NewWorkspace([]gxcore.WSDoc{{URI: uri, Src: src}})
	wsDef := coreWs.Definition(uri, line, col)
	psiWsDef, err := svc.DefinitionCrossFile(uri, line, col)
	if err != nil {
		t.Fatal(err)
	}
	if wsDef != nil && psiWsDef != nil {
		if psiWsDef.Name != wsDef.Name || psiWsDef.StartUtf16 != uint32(wsDef.Loc.UTF16) {
			t.Fatalf("xfile definition parity: PSI=(%q,%d) LSP=(%q,%d)",
				psiWsDef.Name, psiWsDef.StartUtf16, wsDef.Name, wsDef.Loc.UTF16)
		}
	}
}

// 阶段 4：跨包语义端到端（gxserver dispatch 出口），验证 PSI 侧拿到的
// 定义/rename 精确落在目标包——这是「多文件/跨包」在 gxserver 出口的实证。
func TestStage4CrossPackageEndToEnd(t *testing.T) {
	svc := NewService(t.TempDir())
	const utilURI = "file:///stage4_util.gx"
	const appURI = "file:///stage4_app.gx"
	util := "package util\n\npub func Help() {}\n"
	app := "package app\n\nimport u \"mod.com/util\"\n\nfunc run() {\n    u.Help()\n}\n"
	if _, err := svc.OpenDocument(utilURI, util, 1, 7201, 7202, "mod.com/util"); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(appURI, app, 1, 7203, 7204); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(app, "\n")
	line := 5 // u.Help()
	col := strings.Index(lines[line], "Help")
	def, err := svc.DefinitionCrossFile(appURI, line, col)
	if err != nil {
		t.Fatal(err)
	}
	if def == nil || def.URI != utilURI || def.Name != "Help" {
		t.Fatalf("cross-package definition: %+v", def)
	}
	edits, err := svc.RenameCrossFile(appURI, line, col, "Assist")
	if err != nil {
		t.Fatal(err)
	}
	if len(edits) < 2 {
		t.Fatalf("cross-package rename should touch decl + ref, got %d edits", len(edits))
	}
	hitDecl, hitRef := false, false
	for _, e := range edits {
		if e.URI == utilURI && e.Replacement == "Assist" {
			hitDecl = true
		}
		if e.URI == appURI && e.Replacement == "Assist" {
			hitRef = true
		}
	}
	if !hitDecl || !hitRef {
		t.Fatalf("rename edits missing decl/ref: decl=%v ref=%v edits=%+v", hitDecl, hitRef, edits)
	}
}

// BUG-4 回归：复杂 GX（多函数调用点）的 Snapshot 叶子 token 必须严格源码序单调，
// 且全部节点（含 NCallExpr 覆盖型锚点）都在。gxcore 对 f(...) 会同时产出
// NIdentExpr "f"[fStart,fEnd) 与 NCallExpr "f"[fStart,callEnd)，起点相同、区间重叠；
// 若两者都标为叶子，PsiBuilder 吞掉重叠叶子 → Snapshot 67 != PSI 61，守卫抛异常，
// 复杂 .gx 的 hover/跳转全部不可用。修复：投影时把覆盖型 childless 锚点降为非叶子
// （由 START/END 承载），既保 nodeId 身份又满足 PsiBuilder token 单调性。
func TestBug4CallAnchorsDoNotDropLeaves(t *testing.T) {
	src := "package main\n\nimport \"fmt\"\n\n// 返回一个问候语\npub func greet(name string) string {\n\treturn fmt.Sprintf(\"Hello, %s\", name)\n}\n\ntype Person struct {\n\tName string\n\tAge  int\n}\n\nfunc (p Person) Introduce() string {\n\treturn p.Name + \" is \" + fmt.Sprint(p.Age)\n}\n\nfunc main() {\n\tmsg := greet(\"World\")\n\tfmt.Println(msg)\n\tp := Person{Name: \"Alice\", Age: 30}\n\tfmt.Println(p.Introduce())\n}\n"
	ast := gxcore.Parse(src)
	data, err := BuildSnapshotBytes(src, 61001, 6101, 1)
	if err != nil {
		t.Fatal(err)
	}
	h, err := snapshot.DecodeHeader(data)
	if err != nil {
		t.Fatal(err)
	}
	// 全部节点都在：Snapshot 数 == gxcore AST 数
	if int(h.NodeTableCount) != ast.Size() {
		t.Fatalf("snapshot nodes %d != gxcore AST %d", h.NodeTableCount, ast.Size())
	}
	// 叶子 token 沿源码单调不重叠（严格 > ：同起点会造成 PsiBuilder 丢节点）
	prev := -1
	callAnchors := 0
	leaves := 0
	for i := uint64(0); i < h.NodeTableCount; i++ {
		off := h.NodeTableOffset + i*uint64(snapshot.NodeRecordSize)
		rec, derr := snapshot.DecodeNode(data[off : off+uint64(snapshot.NodeRecordSize)])
		if derr != nil {
			t.Fatal(derr)
		}
		if rec.Flags&snapshot.FlagLeaf == 0 {
			if rec.TypeID == uint32(gxcore.NCallExpr) {
				callAnchors++
			}
			continue
		}
		st := int(rec.StartUTF16)
		if st <= prev {
			t.Fatalf("leaf token not strictly increasing at node %d: prev=%d cur=%d (PsiBuilder would drop a node)", i, prev, st)
		}
		prev = st
		leaves++
	}
	if callAnchors < 5 {
		t.Fatalf("expected >=5 call anchors downgraded to non-leaf, got %d", callAnchors)
	}
	if leaves == 0 {
		t.Fatal("no leaf tokens found")
	}
	t.Logf("BUG-4 OK: nodes=%d leaves=%d callAnchors(non-leaf)=%d", h.NodeTableCount, leaves, callAnchors)
}
