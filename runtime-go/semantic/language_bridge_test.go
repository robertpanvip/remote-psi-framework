package semantic_test

// 两个移植语言（simplelang / tsgo）的 Snapshot → LocalTreeView 接入测试。
// 验证：① 能建对象树；② 结构 op 本地短路结果 == 对象树直读参考；
// ③ nodeId 结构路径稳定（重解析不变）；④ 通过 ByIdClient 短路零 IPC。
// 只增不改：不触碰任何现有测试文件。

import (
	"testing"
	"time"

	"remote-psi/runtime-go/semantic"
	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/simplelang"
	"remote-psi/runtime-go/tsgo"
)

// langCase 描述一门语言的接入参数。
type langCase struct {
	name       string
	build      func(src string, sid, did, ver uint64) ([]byte, error)
	src        string
	wantLangID uint32
	minNodes   int
}

func languageCases() []langCase {
	return []langCase{
		{
			name:       "simplelang",
			build:      simplelang.BuildSnapshotBytes,
			src:        "foo = bar\n# a comment\nbaz=qux\n",
			wantLangID: simplelang.LanguageIDSimple,
			minNodes:   5,
		},
		{
			name:       "tsgo",
			build:      tsgo.BuildSnapshotBytes,
			src:        "const x = 1;\nlet y = x;\n",
			wantLangID: tsgo.LanguageIDTSGo,
			minNodes:   5,
		},
	}
}

// allNodes 按对象树Children指针遍历收集全部节点（外部测试包只能走公开 API）。
func allNodes(root *semantic.LocalNode) []*semantic.LocalNode {
	var out []*semantic.LocalNode
	var walk func(n *semantic.LocalNode)
	walk = func(n *semantic.LocalNode) {
		if n == nil {
			return
		}
		out = append(out, n)
		for _, c := range n.Children() {
			walk(c)
		}
	}
	walk(root)
	return out
}

func TestLanguageSnapshotBuildsLocalTreeView(t *testing.T) {
	for _, lc := range languageCases() {
		t.Run(lc.name, func(t *testing.T) {
			data, err := lc.build(lc.src, 100, 7, 1)
			if err != nil {
				t.Fatalf("build snapshot: %v", err)
			}
			view, err := semantic.NewLocalTreeView(data)
			if err != nil {
				t.Fatalf("new local tree view: %v", err)
			}
			if view.Size() < lc.minNodes {
				t.Fatalf("node count %d < %d", view.Size(), lc.minNodes)
			}
			if view.Root() == nil {
				t.Fatal("nil root")
			}
			nodes := allNodes(view.Root())
			if len(nodes) != view.Size() {
				t.Fatalf("reached %d nodes via pointer walk, view has %d", len(nodes), view.Size())
			}
			// 每个非根节点都能沿 parent 链回到根。
			rootID := view.RootID()
			for _, n := range nodes {
				cur := n
				for steps := 0; cur != nil && steps <= view.Size(); steps++ {
					if cur.ID() == rootID {
						break
					}
					cur = cur.Parent()
				}
				if cur == nil || cur.ID() != rootID {
					t.Fatalf("node %d does not reach root %d", n.ID(), rootID)
				}
			}
		})
	}
}

// TestLanguageNodeIDStable 验证同一源码重复解析产出同样的结构路径 nodeId。
func TestLanguageNodeIDStable(t *testing.T) {
	for _, lc := range languageCases() {
		t.Run(lc.name, func(t *testing.T) {
			data1, err := lc.build(lc.src, 1, 7, 1)
			if err != nil {
				t.Fatal(err)
			}
			data2, err := lc.build(lc.src, 2, 7, 1) // snapshotId 不同，树结构应一致
			if err != nil {
				t.Fatal(err)
			}
			v1, _ := semantic.NewLocalTreeView(data1)
			v2, _ := semantic.NewLocalTreeView(data2)
			if v1.Size() != v2.Size() {
				t.Fatalf("size drift: %d vs %d", v1.Size(), v2.Size())
			}
			for _, n := range allNodes(v1.Root()) {
				other := v2.Node(n.ID())
				if other == nil {
					t.Fatalf("id %d not stable across rebuild", n.ID())
				}
				if other.TypeID() != n.TypeID() {
					t.Fatalf("id %d type drift: %d vs %d", n.ID(), n.TypeID(), other.TypeID())
				}
				s1, e1 := n.TextRange()
				s2, e2 := other.TextRange()
				if s1 != s2 || e1 != e2 {
					t.Fatalf("id %d range drift", n.ID())
				}
			}
		})
	}
}

// TestLanguageStructOpsLocalShortcut 验证通过 ByIdClient 的结构 op 短路结果与
// 对象树直读参考一致，且不需要跨进程 server（若误走跨进程会超时报错）。
func TestLanguageStructOpsLocalShortcut(t *testing.T) {
	for _, lc := range languageCases() {
		t.Run(lc.name, func(t *testing.T) {
			data, err := lc.build(lc.src, 200, 7, 1)
			if err != nil {
				t.Fatal(err)
			}
			view, err := semantic.NewLocalTreeView(data)
			if err != nil {
				t.Fatal(err)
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
			client.BindLocalTree(view)

			root := view.Root()
			first := root.FirstChild()
			if first == nil {
				t.Fatal("root has no child")
			}
			deep := first.FirstChild()
			if deep == nil {
				deep = first
			}

			// getParent(deep) 短路 == 对象树 Parent().ID()
			st, ids, err := client.Call(semantic.OpGetParentById, deep.ID())
			if err != nil {
				t.Fatalf("getParent shortcut hit IPC (unexpected): %v", err)
			}
			if st != 0 || len(ids) == 0 || ids[0] != deep.Parent().ID() {
				t.Fatalf("getParent st=%v ids=%v want parent=%d", st, ids, deep.Parent().ID())
			}

			// getChildren(root) 短路 == 对象树 Children id 序列
			_, ids, err = client.Call(semantic.OpGetChildrenById, root.ID())
			if err != nil {
				t.Fatalf("getChildren shortcut hit IPC: %v", err)
			}
			wantIDs := view.Children(root.ID())
			if len(ids) != len(wantIDs) {
				t.Fatalf("children len %d want %d", len(ids), len(wantIDs))
			}
			for i := range ids {
				if ids[i] != wantIDs[i] {
					t.Fatalf("children[%d]=%d want %d", i, ids[i], wantIDs[i])
				}
			}

			// elementType 短路 == 对象树 TypeID
			_, ids, err = client.Call(semantic.OpGetElementTypeById, deep.ID())
			if err != nil {
				t.Fatalf("elementType shortcut hit IPC: %v", err)
			}
			if len(ids) == 0 || ids[0] != uint64(deep.TypeID()) {
				t.Fatalf("elementType=%v want %d", ids, deep.TypeID())
			}
		})
	}
}
