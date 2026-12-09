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
	const want = "32024d085e9922178b01e9d356fa036acc0806d66ba56497ca40d3de9b6b7ab1"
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
