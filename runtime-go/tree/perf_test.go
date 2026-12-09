package tree

import (
	"fmt"
	"strings"
	"testing"
)

// TestAbsoluteNodeIDsFrozen 锁定当前 FNV-1a 派生的绝对 NodeID。
// NodeID 是 Snapshot 与 Kotlin PSI 树按 id 绑定的键，任何漂移都会破坏跨进程
// 句柄一致性（§9 id 统一）。优化 stableID/childPath/addNode 时必须逐值不变。
func TestAbsoluteNodeIDsFrozen(t *testing.T) {
	r := Parse("func add(a, b) { return a; }")
	want := []uint64{
		9225330313608190328,  // file root
		17431761521453132295, // func add
		4488785765915927376,  // param list
		12963054707022879897, // param a
		12337011477782220284, // param b
		3956318890675797830,  // block
		14484765623985746451, // return
		7136504112013697920,  // ref a
	}
	if len(r.Nodes) != len(want) {
		t.Fatalf("node count = %d, want %d", len(r.Nodes), len(want))
	}
	for i, n := range r.Nodes {
		if n.NodeID != want[i] {
			t.Errorf("node[%d] id = %d, want %d", i, n.NodeID, want[i])
		}
	}
}

var benchSink *ParseResult

func benchSource(n int) string {
	var b strings.Builder
	for i := 0; i < n; i++ {
		fmt.Fprintf(&b, "func fn%d(a, b) { return a; }\n", i)
	}
	return b.String()
}

func BenchmarkParse(b *testing.B) {
	for _, n := range []int{10, 100, 1000, 10000} {
		src := benchSource(n)
		b.Run(fmt.Sprintf("funcs=%d", n), func(b *testing.B) {
			b.ReportAllocs()
			var r *ParseResult
			for i := 0; i < b.N; i++ {
				r = Parse(src)
			}
			benchSink = r
		})
	}
}
