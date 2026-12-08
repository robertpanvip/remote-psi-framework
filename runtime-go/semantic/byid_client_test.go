package semantic

import (
	"path/filepath"
	"testing"
	"time"

	"remote-psi/runtime-go/shm"
)

// TestByIdClientOverShm 端到端验证反向 SPSC 环：
// Go 客户端发 getXxxById 纯整数命令 → 模拟 Java 端读请求/查表/写回 id → Go 收 id。
// 全程只传 uint64 id，没有字符串/uri/offset/PsiElement。
func TestByIdClientOverShm(t *testing.T) {
	arenaPath := filepath.Join(t.TempDir(), "byid-arena")
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		t.Fatalf("create arena: %v", err)
	}
	defer w.Close()

	client, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 2*time.Second)
	if err != nil {
		t.Fatalf("new client: %v", err)
	}

	// 模拟 Java 侧注册表：id -> 关系（前序 id：0=FILE,4=VALUE bar,6=PROPERTY bar）
	resolveTable := map[uint64]uint64{4: 6, 9: 11}
	parentTable := map[uint64]uint64{4: 6, 6: 0}
	childrenTable := map[uint64][]uint64{0: {1, 6, 11}, 6: {7, 8, 9}}

	// 模拟 Java 命令服务：读请求环 → 查表 → 写响应环（纯整数）
	serveN := 4
	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < serveN; i++ {
			reqID, payload, ok := w.ByIdRequestRing().TryRead()
			if !ok {
				time.Sleep(50 * time.Microsecond)
				i--
				continue
			}
			op, args, err := DecodeByIdRequest(payload)
			if err != nil || len(args) == 0 {
				w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(1, nil))
				continue
			}
			switch op {
			case OpResolveById:
				if target, ok := resolveTable[args[0]]; ok {
					w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, []uint64{target}))
				} else {
					w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, []uint64{ByIdNull}))
				}
			case OpGetParentById:
				w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, []uint64{parentTable[args[0]]}))
			case OpGetChildrenById:
				w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, childrenTable[args[0]]))
			default:
				w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(1, nil))
			}
		}
	}()

	// Go 侧只持 id：resolve(4) -> 6
	decl, err := client.CallResolve(4)
	if err != nil {
		t.Fatalf("call resolve: %v", err)
	}
	if decl != 6 {
		t.Fatalf("resolve(4): want 6 got %d", decl)
	}

	// getParentById(4) -> 6
	parent, err := client.CallParent(4)
	if err != nil {
		t.Fatalf("call parent: %v", err)
	}
	if parent != 6 {
		t.Fatalf("getParentById(4): want 6 got %d", parent)
	}

	// getChildrenById(0) -> [1,6,11]
	kids, err := client.CallChildren(0)
	if err != nil {
		t.Fatalf("call children: %v", err)
	}
	if len(kids) != 3 || kids[0] != 1 || kids[1] != 6 || kids[2] != 11 {
		t.Fatalf("getChildrenById(0): want [1 6 11] got %v", kids)
	}

	// 未解析的 id -> NULL
	unresolved, err := client.CallResolve(99)
	if err != nil {
		t.Fatalf("call resolve unresolved: %v", err)
	}
	if unresolved != ByIdNull {
		t.Fatalf("resolve(99): want NULL got %d", unresolved)
	}

	<-done
	t.Logf("Go<->Java byId over reverse SPSC: resolve(4)=%d parent(4)=%d children(0)=%v", decl, parent, kids)
}
