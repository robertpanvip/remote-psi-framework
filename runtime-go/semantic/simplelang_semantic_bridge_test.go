package semantic_test

// simplelang 语义层经真实 ByIdClient 的零 IPC 验证。
// 绑定 Go 符号表后 CallResolve/CallGetReferences 必须走本地短路；不启 server，
// 若误走跨进程会因无响应而超时报错——以此证明"跳转/引用"在生产入口可用且零 IPC。

import (
	"testing"
	"time"

	"remote-psi/runtime-go/semantic"
	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/simplelang"
)

func TestSimplelangSemanticOpsLocalShortcut(t *testing.T) {
	const src = "foo=bar\nbar=foo\nbaz=qux\n"
	const snapID, docID, ver = uint64(7001), uint64(7), uint64(3)

	data, err := simplelang.BuildSnapshotBytes(src, snapID, docID, ver)
	if err != nil {
		t.Fatal(err)
	}
	view, err := semantic.NewLocalTreeView(data)
	if err != nil {
		t.Fatal(err)
	}
	tbl, err := simplelang.BuildSymbols(src, snapID, ver)
	if err != nil {
		t.Fatal(err)
	}
	view.BindSymbols(tbl)

	// 找 VALUE bar 的 id 与其应解析到的 PROPERTY bar id。
	var refBar, defBar uint64
	for _, s := range tbl.Symbols() {
		if s.Kind == semantic.KindReference && s.Name == "bar" {
			refBar = s.NodeID
		}
		if s.Kind == semantic.KindDefinition && s.Name == "bar" {
			defBar = s.NodeID
		}
	}
	if refBar == 0 || defBar == 0 {
		t.Fatalf("bar symbols missing: ref=%d def=%d", refBar, defBar)
	}

	w, err := shm.CreateArenaWithById(t.TempDir()+"/arena", 2, 1<<16, 1<<14)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	client, err := semantic.NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 150*time.Millisecond)
	if err != nil {
		t.Fatal(err)
	}
	client.BindLocalTree(view) // 绑定对象树 + 符号表

	// 跳转：CallResolve(VALUE bar) → PROPERTY bar，零 IPC。
	resolved, err := client.CallResolve(refBar)
	if err != nil {
		t.Fatalf("CallResolve hit IPC (unexpected): %v", err)
	}
	if resolved != defBar {
		t.Fatalf("CallResolve(VALUE bar)=%d want PROPERTY bar=%d", resolved, defBar)
	}

	// 引用：CallGetReferences(PROPERTY bar) → [VALUE bar]，零 IPC。
	refs, err := client.CallGetReferences(defBar)
	if err != nil {
		t.Fatalf("CallGetReferences hit IPC (unexpected): %v", err)
	}
	if len(refs) != 1 || refs[0] != refBar {
		t.Fatalf("CallGetReferences(PROPERTY bar)=%v want [%d]", refs, refBar)
	}

	// 未解析 VALUE qux：Table 无精确边；byId 协议约定 resolve 返回 ByIdNull
	// （MaxUint64，等价于 Kotlin PsiReference.resolve()==null），零 IPC。
	var refQux uint64
	for _, s := range tbl.Symbols() {
		if s.Kind == semantic.KindReference && s.Name == "qux" {
			refQux = s.NodeID
		}
	}
	if got, err := client.CallResolve(refQux); err != nil || got != semantic.ByIdNull {
		t.Fatalf("CallResolve(VALUE qux)=%d err=%v want ByIdNull(%d)", got, err, semantic.ByIdNull)
	}
}
