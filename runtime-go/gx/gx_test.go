package gx

import (
	"crypto/sha256"
	"encoding/hex"
	"strings"
	"testing"

	gxcore "github.com/robertpanvip/gox-core/pkg/gxcore"
	"remote-psi/runtime-go/semantic"
	"remote-psi/runtime-go/snapshot"
)

const gxSample = `package main

pub func Greet(name string) string {
    let msg = name
    return msg
}

func main() {
    sig count = 0
    let x = Greet("hi")
    Greet(x)
}
`

func TestBuildSnapshotBytes(t *testing.T) {
	data, err := BuildSnapshotBytes(gxSample, 1001, 4101, 7)
	if err != nil {
		t.Fatal(err)
	}
	h, err := snapshot.DecodeHeader(data)
	if err != nil {
		t.Fatal(err)
	}
	if h.LanguageID != LanguageIDGX {
		t.Errorf("LanguageID = %d, want %d", h.LanguageID, LanguageIDGX)
	}
	if h.ParserVersion != ParserVersionGX {
		t.Errorf("ParserVersion = %d, want %d", h.ParserVersion, ParserVersionGX)
	}
	if h.SnapshotID != 1001 || h.DocumentVersion != 7 {
		t.Errorf("header ids: snap=%d ver=%d", h.SnapshotID, h.DocumentVersion)
	}
	if !strings.Contains(string(data), "Greet") {
		t.Error("snapshot should contain source text with Greet")
	}
}

// TestSnapshotByteGuard 固化当前 gxcore AST → Snapshot 的字节指纹。
// parser/AST 任何有意改动都要同步更新这里（与 simplelang/toml/json 同款字节守卫）。
func TestSnapshotByteGuard(t *testing.T) {
	data, err := BuildSnapshotBytes(gxSample, 1001, 4101, 7)
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(data)
	got := hex.EncodeToString(sum[:])
	// 由当前 gxcore AST 生成：go test -run TestSnapshotByteGuard -v 读取 SNAPSHOT_SHA256。
	// 2026-12-10 阶段4：BuildSnapshotBytes 改为按"子树最小叶子偏移"排序的源码序
	// 前序（修 gxcore 声明锚点乱序导致 PsiBuilder 丢节点的 ABI bug），字节指纹更新。
	// 2026-12-10 BUG-4：覆盖型 childless 锚点（NCallExpr 与同起点 NIdentExpr 区间
	// 重叠）降为非叶子，避免 PsiBuilder 吞掉重叠叶子致 Snapshot/PSI 节点数不符，
	// 字节指纹再次更新。
	const want = "71a93c523064cbf076cfb506721186359eb1264fbf1b649d53692b8c52e29d88"
	if want != "" && got != want {
		t.Fatalf("snapshot bytes drifted: got %s, want %s", got, want)
	}
	t.Logf("SNAPSHOT_SHA256=%s", got)
}

func TestLocalTreeViewZeroIPC(t *testing.T) {
	data, err := BuildSnapshotBytes(gxSample, 1001, 4101, 7)
	if err != nil {
		t.Fatal(err)
	}
	view, err := semantic.NewLocalTreeView(data)
	if err != nil {
		t.Fatal(err)
	}
	if view.Size() < 5 {
		t.Fatalf("tree too small: %d", view.Size())
	}
	root := view.Root()
	if root == nil {
		t.Fatal("nil root")
	}
	if got := view.ElementType(root.ID()); got != uint32(gxcore.NFile) {
		t.Errorf("root type = %d, want NFile=%d", got, gxcore.NFile)
	}
	// 结构导航全部本地对象指针（零 IPC）：父/子/文本区间。
	children := view.Children(root.ID())
	if len(children) == 0 {
		t.Fatal("root has no children")
	}
	for _, cid := range children {
		if !view.Contains(cid) {
			t.Errorf("child %d not in view", cid)
		}
	}
	// 前序 id 稳定：同源码两次 Build 的字节完全一致。
	data2, _ := BuildSnapshotBytes(gxSample, 1001, 4101, 7)
	if string(data2) != string(data) {
		t.Error("snapshot bytes not deterministic")
	}
}

func TestBuildSymbolsExactEdges(t *testing.T) {
	tbl, err := BuildSymbols(gxSample, 1001, 7)
	if err != nil {
		t.Fatal(err)
	}
	// 找 Greet 函数声明与两个调用引用。
	var defID uint64
	var refIDs []uint64
	for _, s := range tbl.Symbols() {
		if s.Name != "Greet" {
			continue
		}
		if s.Kind == semantic.KindDefinition {
			defID = s.NodeID
		} else {
			refIDs = append(refIDs, s.NodeID)
		}
	}
	if defID == 0 {
		t.Fatal("no Greet definition symbol")
	}
	if len(refIDs) != 2 {
		t.Fatalf("Greet refs = %d, want 2", len(refIDs))
	}
	for _, rid := range refIDs {
		if got := tbl.Resolve(rid); got != defID {
			t.Errorf("Resolve(%d) = %d, want %d", rid, got, defID)
		}
	}
	refs := tbl.FindUsages(defID)
	if len(refs) != 2 {
		t.Errorf("FindUsages(Greet) = %d, want 2", len(refs))
	}
}

func TestBuildSymbolsVocabulary(t *testing.T) {
	// 词法作用域：参数 name 的引用应绑定参数，跨函数不串（gxcore 用 compiler.Bind）。
	src := `func A(name string) string { return name }
func B(name string) string { return name }
`
	tbl, err := BuildSymbols(src, 2001, 1)
	if err != nil {
		t.Fatal(err)
	}
	// 两个参数定义 + 两个引用，各自绑定自己的参数（边目标不同）。
	defs := map[uint64]bool{}
	edgeCount := 0
	for _, s := range tbl.Symbols() {
		if s.Name == "name" && s.Kind == semantic.KindDefinition {
			defs[s.NodeID] = true
		}
	}
	seenTargets := map[uint64]int{}
	for _, s := range tbl.Symbols() {
		if s.Name == "name" && s.Kind == semantic.KindReference {
			d := tbl.Resolve(s.NodeID)
			if d == 0 {
				t.Error("name ref unresolved")
				continue
			}
			if !defs[d] {
				t.Errorf("resolve target %d is not a parameter def", d)
			}
			seenTargets[d]++
			edgeCount++
		}
	}
	if edgeCount != 2 {
		t.Fatalf("name edges = %d, want 2", edgeCount)
	}
	if len(seenTargets) != 2 {
		t.Errorf("two refs should bind to two distinct params, got %d targets", len(seenTargets))
	}
}

// TestServiceDefinitionNearbyStar 对标 gopls definition/nearby.txt：PSI 侧经
// gx.Service.Definition 走 gxcore.Query，光标落在 `*T` 的 '*' 上也应解析到 type T。
// 这是"核心写在 gox-core、既服务 LSP 也服务 PSI"架构的端到端守门。
func TestServiceDefinitionNearbyStar(t *testing.T) {
	src := "package main\n\ntype T int\n\nvar _ *T\n"
	svc := NewService(t.TempDir())
	const uri = "file:///psi_nearby.gx"
	if _, err := svc.OpenDocument(uri, src, 1, 9001, 9101); err != nil {
		t.Fatal(err)
	}
	def, err := svc.Definition(uri, 4, 6) // 光标在 '*'
	if err != nil {
		t.Fatal(err)
	}
	if def == nil {
		t.Fatal("Definition('*') 返回 nil，期望跳到 type T")
	}
	if def.Name != "T" {
		t.Fatalf("definition name = %q, want T", def.Name)
	}
	// type T 声明：第 2 行 "type T int"，T 在字节列 5 → UTF-16 偏移 = 14+5 = 19。
	if def.StartUtf16 != 19 {
		t.Fatalf("definition startUtf16 = %d, want 19（type T 声明锚点）", def.StartUtf16)
	}
}

// TestServiceCrossFileDefinition 对标 gopls：PSI 侧经 gxcore.Workspace 跨文件跳定义。
func TestServiceCrossFileDefinition(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriA, uriB = "file:///cross_a.gx", "file:///cross_b.gx"
	srcA := "package main\n\ntype T int\n\nfunc helper() T { return 1 }\n"
	srcB := "package main\n\nfunc use() T { return helper() }\n"
	if _, err := svc.OpenDocument(uriA, srcA, 1, 9001, 9101); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriB, srcB, 1, 9002, 9102); err != nil {
		t.Fatal(err)
	}
	helperCol := strings.Index(strings.Split(srcB, "\n")[2], "helper()") + 2
	def, err := svc.DefinitionCrossFile(uriB, 2, helperCol)
	if err != nil {
		t.Fatal(err)
	}
	if def == nil || def.URI != uriA || def.Name != "helper" {
		t.Fatalf("跨文件定义应跳 a.gx helper，得到 %+v", def)
	}
}

// TestServiceCrossFileReferences PSI 侧跨文件引用：a.gx 声明 + b.gx 引用。
func TestServiceCrossFileReferences(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriA, uriB = "file:///cr_a.gx", "file:///cr_b.gx"
	srcA := "package main\n\nfunc helper() int { return 1 }\n\nfunc aUse() int { return helper() }\n"
	srcB := "package main\n\nfunc bUse() int { return helper() }\n"
	if _, err := svc.OpenDocument(uriA, srcA, 1, 9011, 9111); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriB, srcB, 1, 9012, 9112); err != nil {
		t.Fatal(err)
	}
	declCol := strings.Index(strings.Split(srcA, "\n")[2], "helper") + 1
	refs, err := svc.ReferencesCrossFile(uriA, 2, declCol)
	if err != nil {
		t.Fatal(err)
	}
	var sawA, sawB bool
	for _, r := range refs {
		if r.URI == uriA {
			sawA = true
		}
		if r.URI == uriB {
			sawB = true
		}
	}
	if !sawA || !sawB {
		t.Fatalf("跨文件引用应含 a.gx 与 b.gx，得到 %+v", refs)
	}
}

// TestServiceCrossFileRename PSI 侧跨文件 rename 编辑。
func TestServiceCrossFileRename(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriA, uriB = "file:///rn_a.gx", "file:///rn_b.gx"
	srcA := "package main\n\nfunc helper() int { return 1 }\n"
	srcB := "package main\n\nfunc use() int { return helper() }\n"
	if _, err := svc.OpenDocument(uriA, srcA, 1, 9021, 9121); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriB, srcB, 1, 9022, 9122); err != nil {
		t.Fatal(err)
	}
	declCol := strings.Index(strings.Split(srcA, "\n")[2], "helper") + 1
	edits, err := svc.RenameCrossFile(uriA, 2, declCol, "assist")
	if err != nil {
		t.Fatal(err)
	}
	var sawA, sawB bool
	for _, e := range edits {
		if e.URI == uriA {
			sawA = true
		}
		if e.URI == uriB {
			sawB = true
		}
		if e.Replacement != "assist" {
			t.Fatalf("replacement = %q", e.Replacement)
		}
		if e.EndUtf16-e.StartUtf16 != uint32(len("helper")) {
			t.Fatalf("edit 区间应恰为 helper 长度 6，得到 %d", e.EndUtf16-e.StartUtf16)
		}
	}
	if !sawA || !sawB {
		t.Fatalf("跨文件 rename 应含 a.gx 与 b.gx，得到 %+v", edits)
	}
}

// TestServiceCrossPackageDefinition 对标 gopls definition/import.txt：PSI 侧经
// gxcore.Workspace 跨包解析 imp.Sym 到被导入包的 pub 声明。
func TestServiceCrossPackageDefinition(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriPkg, uriApp = "file:///xp_foo.gx", "file:///app_pkg.gx"
	srcPkg := "package foo\n\npub func doFoo() {}\n"
	srcApp := "package app\n\nimport myfoo \"mod.com/foo\"\n\nfunc run() {\n    myfoo.doFoo()\n}\n"
	if _, err := svc.OpenDocument(uriPkg, srcPkg, 1, 9201, 9301); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9202, 9302); err != nil {
		t.Fatal(err)
	}
	col := strings.Index(strings.Split(srcApp, "\n")[5], "doFoo")
	def, err := svc.DefinitionCrossFile(uriApp, 5, col)
	if err != nil {
		t.Fatal(err)
	}
	if def == nil || def.URI != uriPkg || def.Name != "doFoo" {
		t.Fatalf("跨包定义应跳 foo.gx doFoo，得到 %+v", def)
	}
}

// TestServiceCrossPackageRename PSI 侧跨包 rename：声明 + selector 都改。
func TestServiceCrossPackageRename(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriPkg, uriApp = "file:///xr_foo.gx", "file:///app_rn.gx"
	srcPkg := "package foo\n\npub func doFoo() {}\n"
	srcApp := "package app\n\nimport myfoo \"mod.com/foo\"\n\nfunc run() {\n    myfoo.doFoo()\n}\n"
	if _, err := svc.OpenDocument(uriPkg, srcPkg, 1, 9211, 9311); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9212, 9312); err != nil {
		t.Fatal(err)
	}
	col := strings.Index(strings.Split(srcApp, "\n")[5], "doFoo")
	edits, err := svc.RenameCrossFile(uriApp, 5, col, "doWork")
	if err != nil {
		t.Fatal(err)
	}
	var sawPkg, sawApp bool
	for _, e := range edits {
		if e.URI == uriPkg {
			sawPkg = true
		}
		if e.URI == uriApp {
			sawApp = true
		}
		if e.Replacement != "doWork" {
			t.Fatalf("replacement = %q", e.Replacement)
		}
	}
	if !sawPkg || !sawApp {
		t.Fatalf("跨包 rename 应含 foo.gx 与 app.gx，得到 %+v", edits)
	}
}

// TestServiceDotImportDefinition PSI 侧点导入裸名跳转：
// import . "mod.com/foo" 后 doFoo() 跳到被导入包的 pub 声明。
func TestServiceDotImportDefinition(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriPkg, uriApp = "file:///dot_foo.gx", "file:///dot_app.gx"
	srcPkg := "package foo\n\npub func doFoo() {}\n"
	srcApp := "package app\n\nimport . \"mod.com/foo\"\n\nfunc run() {\n    doFoo()\n}\n"
	if _, err := svc.OpenDocument(uriPkg, srcPkg, 1, 9221, 9321); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9222, 9322); err != nil {
		t.Fatal(err)
	}
	col := strings.Index(strings.Split(srcApp, "\n")[5], "doFoo")
	def, err := svc.DefinitionCrossFile(uriApp, 5, col)
	if err != nil {
		t.Fatal(err)
	}
	if def == nil || def.URI != uriPkg || def.Name != "doFoo" {
		t.Fatalf("点导入裸名定义应跳 foo.gx doFoo，得到 %+v", def)
	}
}

// TestServiceDotImportRename PSI 侧点导入裸名 rename：声明 + 调用点都改。
func TestServiceDotImportRename(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriPkg, uriApp = "file:///dot_rn_foo.gx", "file:///dot_rn_app.gx"
	srcPkg := "package foo\n\npub func doFoo() {}\n"
	srcApp := "package app\n\nimport . \"mod.com/foo\"\n\nfunc run() {\n    doFoo()\n}\n"
	if _, err := svc.OpenDocument(uriPkg, srcPkg, 1, 9231, 9331); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9232, 9332); err != nil {
		t.Fatal(err)
	}
	col := strings.Index(strings.Split(srcApp, "\n")[5], "doFoo")
	edits, err := svc.RenameCrossFile(uriApp, 5, col, "doWork")
	if err != nil {
		t.Fatal(err)
	}
	var sawPkg, sawApp bool
	for _, e := range edits {
		if e.URI == uriPkg {
			sawPkg = true
		}
		if e.URI == uriApp {
			sawApp = true
		}
		if e.Replacement != "doWork" {
			t.Fatalf("replacement = %q", e.Replacement)
		}
	}
	if !sawPkg || !sawApp {
		t.Fatalf("点导入 rename 应含 foo.gx 声明与 app.gx 裸名，得到 %+v", edits)
	}
}

// TestServiceCrossPackageMethodDefinition PSI 侧跨包方法接收者解析：
// t := makeThing() 的返回类型 f.Thing，t.DoWork() 跳到被导入包 pub 方法。
func TestServiceCrossPackageMethodDefinition(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriPkg, uriApp = "file:///ml_foo.gx", "file:///ml_app.gx"
	srcPkg := "package foo\n\npub type Thing int\n\npub func (t Thing) DoWork() {}\n"
	srcApp := "package app\n\nimport f \"mod.com/foo\"\n\nfunc makeThing() f.Thing { return 1 }\n\nfunc run() {\n    t := makeThing()\n    t.DoWork()\n}\n"
	if _, err := svc.OpenDocument(uriPkg, srcPkg, 1, 9241, 9341); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9242, 9342); err != nil {
		t.Fatal(err)
	}
	col := strings.Index(strings.Split(srcApp, "\n")[8], "DoWork")
	def, err := svc.DefinitionCrossFile(uriApp, 8, col)
	if err != nil {
		t.Fatal(err)
	}
	if def == nil || def.URI != uriPkg || def.Name != "DoWork" {
		t.Fatalf("跨包方法定义应跳 foo.gx DoWork，得到 %+v", def)
	}
}

// TestServiceCrossPackageMethodRename PSI 侧跨包方法 rename：声明 + 调用点都改。
func TestServiceCrossPackageMethodRename(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriPkg, uriApp = "file:///ml_rn_foo.gx", "file:///ml_rn_app.gx"
	srcPkg := "package foo\n\npub type Thing int\n\npub func (t Thing) DoWork() {}\n"
	srcApp := "package app\n\nimport f \"mod.com/foo\"\n\nfunc makeThing() f.Thing { return 1 }\n\nfunc run() {\n    t := makeThing()\n    t.DoWork()\n}\n"
	if _, err := svc.OpenDocument(uriPkg, srcPkg, 1, 9251, 9351); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9252, 9352); err != nil {
		t.Fatal(err)
	}
	col := strings.Index(strings.Split(srcApp, "\n")[8], "DoWork")
	edits, err := svc.RenameCrossFile(uriApp, 8, col, "doWork")
	if err != nil {
		t.Fatal(err)
	}
	var sawPkg, sawApp bool
	for _, e := range edits {
		if e.URI == uriPkg {
			sawPkg = true
		}
		if e.URI == uriApp {
			sawApp = true
		}
		if e.Replacement != "doWork" {
			t.Fatalf("replacement = %q", e.Replacement)
		}
	}
	if !sawPkg || !sawApp {
		t.Fatalf("跨包方法 rename 应含声明与调用点，得到 %+v", edits)
	}
}

// §10.15：TypeDefinition / Implementation PSI 守门（与 LSP 同源 gxcore）。
func TestServiceTypeDefinitionCrossPackage(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriPkg, uriApp = "file:///td_foo.gx", "file:///td_app.gx"
	srcPkg := "package foo\n\npub type Thing int\n"
	srcApp := "package app\n\nimport f \"mod.com/foo\"\n\nfunc run() {\n    var t f.Thing\n    t.DoWork()\n}\n"
	if _, err := svc.OpenDocument(uriPkg, srcPkg, 1, 9261, 9361); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9262, 9362); err != nil {
		t.Fatal(err)
	}
	line := strings.Split(srcApp, "\n")[5]
	def, err := svc.TypeDefinitionCrossFile(uriApp, 5, strings.Index(line, "t f.Thing"))
	if err != nil {
		t.Fatal(err)
	}
	if def == nil || def.URI != uriPkg || def.Name != "Thing" {
		t.Fatalf("PSI typeDefinition 应跳 foo.gx Thing，得到 %+v", def)
	}
}

func TestServiceImplementations(t *testing.T) {
	svc := NewService(t.TempDir())
	const uri = "file:///impl_svc.gx"
	src := "package foo\n\npub type Worker interface {\n    pub work()\n}\n\npub type A int\npub func (a A) work() {}\n\npub type B int\npub func (b B) work() {}\n"
	if _, err := svc.OpenDocument(uri, src, 1, 9271, 9371); err != nil {
		t.Fatal(err)
	}
	line := strings.Split(src, "\n")[2]
	impls, err := svc.ImplementationsCrossFile(uri, 2, strings.Index(line, "Worker"))
	if err != nil {
		t.Fatal(err)
	}
	names := map[string]bool{}
	for _, d := range impls {
		names[d.Name] = true
	}
	if !names["A"] || !names["B"] {
		t.Fatalf("PSI implementation 应含 A、B，得到 %+v", impls)
	}
}

// §10.16：别名展开 + 链式 receiver 的 PSI 守门（走 DefinitionCrossFile）。
func TestServiceAliasAndChainDefinition(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriFoo, uriApp = "file:///ac_foo.gx", "file:///ac_app.gx"
	srcFoo := "package foo\n\npub type Thing int\n\npub func (t Thing) DoWork() {}\n"
	srcApp := "package app\n\nimport f \"mod.com/foo\"\n\ntype MyThing = f.Thing\n\ntype Box struct {\n    inner f.Thing\n}\n\nfunc run() {\n    var a MyThing\n    a.DoWork()\n    var b Box\n    b.inner.DoWork()\n}\n"
	if _, err := svc.OpenDocument(uriFoo, srcFoo, 1, 9281, 9381); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9282, 9382); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(srcApp, "\n")
	// alias a.DoWork() 在 line12
	def1, err := svc.DefinitionCrossFile(uriApp, 12, strings.Index(lines[12], "DoWork"))
	if err != nil {
		t.Fatal(err)
	}
	if def1 == nil || def1.Name != "DoWork" || def1.URI != uriFoo {
		t.Fatalf("别名方法定义应跳 foo.gx DoWork，得到 %+v", def1)
	}
	// 字段链 b.inner.DoWork() 在 line14
	def2, err := svc.DefinitionCrossFile(uriApp, 14, strings.Index(lines[14], "DoWork"))
	if err != nil {
		t.Fatal(err)
	}
	if def2 == nil || def2.Name != "DoWork" || def2.URI != uriFoo {
		t.Fatalf("字段链方法定义应跳 foo.gx DoWork，得到 %+v", def2)
	}
}

// §10.17：Completion / Signature PSI 守门（与 LSP 同源 gxcore）。
func TestServiceCompletionAt(t *testing.T) {
	svc := NewService(t.TempDir())
	const uri = "file:///psi_comp.gx"
	src := "package foo\n\npub type Thing int\n\npub func (t Thing) DoWork() {}\n\nfunc run() {\n    var t Thing\n    t.\n}\n"
	if _, err := svc.OpenDocument(uri, src, 1, 9291, 9391); err != nil {
		t.Fatal(err)
	}
	line := 8
	col := strings.Index(strings.Split(src, "\n")[line], "t.") + 2
	cands, err := svc.CompletionAt(uri, line, col)
	if err != nil {
		t.Fatal(err)
	}
	var found bool
	for _, c := range cands {
		if c.Name == "DoWork" {
			found = true
		}
	}
	if !found {
		t.Fatalf("t. 补全应含 DoWork，得到 %+v", cands)
	}
}

func TestServiceSignatureAt(t *testing.T) {
	svc := NewService(t.TempDir())
	const uri = "file:///psi_sig.gx"
	src := "package foo\n\npub func Add(a int, b string) int { return 0 }\n\nfunc run() {\n    Add(1, \"x\")\n}\n"
	if _, err := svc.OpenDocument(uri, src, 1, 9292, 9392); err != nil {
		t.Fatal(err)
	}
	line := 5
	col := strings.Index(strings.Split(src, "\n")[line], "\"x\"")
	sig, err := svc.SignatureAt(uri, line, col)
	if err != nil {
		t.Fatal(err)
	}
	if sig == nil || !strings.Contains(sig.Label, "Add") || !strings.Contains(sig.Label, "string") {
		t.Fatalf("签名不符: %+v", sig)
	}
	if sig.ActiveParam != 1 {
		t.Fatalf("活动参数应为 1: %+v", sig)
	}
}

// §10.18：同名包路径末段冲突 PSI 守门（ImportPath 区分 a/util 与 b/util）。
func TestServiceSamePackageSeparated(t *testing.T) {
	svc := NewService(t.TempDir())
	const uriA, uriB, uriApp = "file:///sp_a.gx", "file:///sp_b.gx", "file:///sp_app.gx"
	srcUtil := "package util\n\npub func Help() {}\n"
	srcApp := "package app\n\nimport au \"mod.com/a/util\"\nimport bu \"mod.com/b/util\"\n\nfunc run() {\n    au.Help()\n    bu.Help()\n}\n"
	if _, err := svc.OpenDocument(uriA, srcUtil, 1, 9301, 9401, "mod.com/a/util"); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriB, srcUtil, 1, 9302, 9402, "mod.com/b/util"); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.OpenDocument(uriApp, srcApp, 1, 9303, 9403); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(srcApp, "\n")
	// au.Help() 在 line6，bu.Help() 在 line7。
	defA, err := svc.DefinitionCrossFile(uriApp, 6, strings.Index(lines[6], "Help"))
	if err != nil {
		t.Fatal(err)
	}
	defB, err := svc.DefinitionCrossFile(uriApp, 7, strings.Index(lines[7], "Help"))
	if err != nil {
		t.Fatal(err)
	}
	if defA == nil || defA.URI != uriA {
		t.Fatalf("au.Help 应跳 a/util，得到 %+v", defA)
	}
	if defB == nil || defB.URI != uriB {
		t.Fatalf("bu.Help 应跳 b/util，得到 %+v", defB)
	}
}
