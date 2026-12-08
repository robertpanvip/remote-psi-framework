package semantic

import (
	"reflect"
	"testing"
)

func TestByIdRequestRoundTrip(t *testing.T) {
	cases := []struct {
		op   ByIdOp
		args []uint64
	}{
		{OpGetParentById, []uint64{4}},
		{OpGetChildrenById, []uint64{0}},
		{OpResolveById, []uint64{4}},
		{OpIsReferenceToById, []uint64{4, 6}},
		{OpFindChildrenOfTypeById, []uint64{0, 42}},
		{OpGetReferencesById, nil},
	}
	for _, c := range cases {
		wire := EncodeByIdRequest(c.op, c.args)
		gotOp, gotArgs, err := DecodeByIdRequest(wire)
		if err != nil {
			t.Fatalf("decode: %v", err)
		}
		if gotOp != c.op {
			t.Fatalf("op: want %d got %d", c.op, gotOp)
		}
		if !reflect.DeepEqual(gotArgs, c.args) && !(len(gotArgs) == 0 && len(c.args) == 0) {
			t.Fatalf("args: want %v got %v", c.args, gotArgs)
		}
	}
}

func TestByIdResponseRoundTrip(t *testing.T) {
	cases := []struct {
		status uint32
		ids    []uint64
	}{
		{0, []uint64{6}},          // resolve(4) -> 6
		{0, []uint64{4, 9, 14}},   // references(6) -> [4,9,14]
		{0, nil},                  // 空结果
		{1, []uint64{ByIdNull}},   // 错误/空句柄
	}
	for _, c := range cases {
		wire := EncodeByIdResponse(c.status, c.ids)
		gotStatus, gotIDs, err := DecodeByIdResponse(wire)
		if err != nil {
			t.Fatalf("decode: %v", err)
		}
		if gotStatus != c.status {
			t.Fatalf("status: want %d got %d", c.status, gotStatus)
		}
		if !reflect.DeepEqual(gotIDs, c.ids) && !(len(gotIDs) == 0 && len(c.ids) == 0) {
			t.Fatalf("ids: want %v got %v", c.ids, gotIDs)
		}
	}
}

// TestByIdWireIsPureIntegers 验证协议里没有任何字符串/浮点——每条消息都是 8 字节对齐的整数。
func TestByIdWireIsPureIntegers(t *testing.T) {
	wire := EncodeByIdRequest(OpResolveById, []uint64{4})
	if len(wire)%8 != 0 {
		t.Fatalf("request wire not 8-byte aligned: %d", len(wire))
	}
	resp := EncodeByIdResponse(0, []uint64{6})
	if len(resp)%8 != 0 {
		t.Fatalf("response wire not 8-byte aligned: %d", len(resp))
	}
	if ByIdNull != ^uint64(0) {
		t.Fatalf("NULL handle mismatch")
	}
}

// TestGoFacingByIdOnly 模拟 Go 侧的完整视角：编码请求 -> 「Java 语义」按 id 查表 ->
// 编码 id 响应 -> Go 解码。全程 Go 只持有 uint64 id，不接触任何 PsiElement/字符串。
func TestGoFacingByIdOnly(t *testing.T) {
	// 模拟 Java 侧注册表：id -> 声明/引用关系（前序 id：0=FILE,4=VALUE bar,6=PROPERTY bar）。
	resolveTable := map[uint64]uint64{4: 6, 9: 11}
	referencesTable := map[uint64][]uint64{6: {4}, 11: {9}}

	call := func(op ByIdOp, args []uint64) (uint32, []uint64) {
		reqWire := EncodeByIdRequest(op, args)
		gotOp, gotArgs, err := DecodeByIdRequest(reqWire)
		if err != nil || len(gotArgs) == 0 {
			t.Fatalf("bad request: %v", err)
		}
		switch gotOp {
		case OpResolveById:
			if target, ok := resolveTable[gotArgs[0]]; ok {
				return 0, []uint64{target}
			}
			return 0, []uint64{ByIdNull}
		case OpGetReferencesById:
			return 0, referencesTable[gotArgs[0]]
		}
		return 1, nil
	}

	// Go 只知道 VALUE 的 id=4（来自本地 Snapshot 的 nodeId）。
	_, resolved := call(OpResolveById, []uint64{4})
	if len(resolved) != 1 || resolved[0] != 6 {
		t.Fatalf("resolve(4): want [6] got %v", resolved)
	}
	_, usages := call(OpGetReferencesById, resolved)
	if len(usages) != 1 || usages[0] != 4 {
		t.Fatalf("references(6): want [4] got %v", usages)
	}
	t.Logf("Go-facing byId: valueId=4 -> declId=%d -> usages=%v (pure uint64)", resolved[0], usages)
}

func TestByIdBatchRoundTrip(t *testing.T) {
	subs := [][]byte{
		EncodeByIdRequest(OpGetParentById, []uint64{4}),
		EncodeByIdRequest(OpGetChildrenById, []uint64{0}),
		EncodeByIdRequest(OpGetFirstChildById, []uint64{0}),
	}
	batch := EncodeByIdBatch(subs)
	if !IsByIdBatch(batch) {
		t.Fatalf("batch not recognized")
	}
	if len(batch)%8 != 0 {
		t.Fatalf("batch request not 8-byte aligned: %d", len(batch))
	}
	got, err := DecodeByIdBatch(batch)
	if err != nil {
		t.Fatalf("decode batch: %v", err)
	}
	if len(got) != len(subs) {
		t.Fatalf("sub count: want %d got %d", len(subs), len(got))
	}
	for i := range subs {
		op, args, err := DecodeByIdRequest(got[i])
		if err != nil {
			t.Fatalf("sub %d decode: %v", i, err)
		}
		wantOp, wantArgs, _ := DecodeByIdRequest(subs[i])
		if op != wantOp || len(args) != len(wantArgs) {
			t.Fatalf("sub %d mismatch: want (%d,%v) got (%d,%v)", i, wantOp, wantArgs, op, args)
		}
	}
}

func TestByIdBatchResponseRoundTrip(t *testing.T) {
	subs := [][]byte{
		EncodeByIdResponse(0, []uint64{6}),
		EncodeByIdResponse(0, []uint64{1, 2, 3}),
		EncodeByIdResponse(1, nil),
	}
	batch := EncodeByIdBatchResponse(subs)
	got, err := DecodeByBatchResponse(batch)
	if err != nil {
		t.Fatalf("decode batch response: %v", err)
	}
	if len(got) != len(subs) {
		t.Fatalf("sub count: want %d got %d", len(subs), len(got))
	}
	for i := range subs {
		st, ids, err := DecodeByIdResponse(got[i])
		if err != nil {
			t.Fatalf("sub %d decode: %v", i, err)
		}
		wantSt, wantIDs, _ := DecodeByIdResponse(subs[i])
		if st != wantSt || len(ids) != len(wantIDs) {
			t.Fatalf("sub %d mismatch", i)
		}
	}
}
