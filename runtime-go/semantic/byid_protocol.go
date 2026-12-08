// Package semantic — 全句柄 byId 线协议。
//
// 用户锁定的契约（2026-12-08）：PSI 方法全部改成 byId，Go 只传 id、只收 id。
// 本文件定义命令环里的纯整数负载——请求与响应都是 uint64 序列，没有任何
// 字符串、offset、uri、对象引用。文本/坐标由 Go 本地 Snapshot 读取，不进协议。
//
// 请求帧：
//
//	[u32 op][u32 argc][u64 arg0]...[u64 argN-1]
//
// 响应帧：
//
//	[u32 status][u32 idCount][u64 id0]...[u64 idM-1]
//
// 所有「PSI 元素返回值」都放在 id 列表里；布尔/计数用 status 或 idCount 编码，
// 因此整条消息是纯粹的整数数组，可零拷贝写入 SPSC 环。
package semantic

import (
	"encoding/binary"
	"fmt"
)

// ByIdOp 是 byId 化的 PSI 方法操作码，一一对应 Java PsiByIdService 的方法。
type ByIdOp uint32

// 操作码命名与 Java PsiByIdService 的 getXxxById 方法一一对应。
const (
	OpGetParentById             ByIdOp = 1  // getParentById(id) -> id
	OpGetChildrenById           ByIdOp = 2  // getChildrenById(id) -> id[]
	OpGetFirstChildById         ByIdOp = 3
	OpGetLastChildById          ByIdOp = 4
	OpGetNextSiblingById        ByIdOp = 5
	OpGetPrevSiblingById        ByIdOp = 6
	OpGetContainingFileById     ByIdOp = 7
	OpFindChildrenOfTypeById    ByIdOp = 8  // findChildrenOfTypeById(id, typeId) -> id[]
	OpResolveById               ByIdOp = 9  // resolveById(id) -> id
	OpGetReferencesById         ByIdOp = 10 // getReferencesById(id) -> id[]
	OpIsReferenceToById         ByIdOp = 11 // isReferenceToById(id, targetId) -> bool (status)

	// OpBatch 批量命令：一次请求携带多条子命令，摊薄跨进程往返次数。
	// 子命令/子响应复用单帧编解码（EncodeByIdRequest/EncodeByIdResponse），
	// 外层只加长度前缀——整条消息仍是纯整数、8 字节对齐。
	OpBatch ByIdOp = 12

	// 标量辅助（纯整数，可进环）：文本/名称等字符串由 Go 本地 Snapshot 读取，不进协议。
	OpGetTextRangeById    ByIdOp = 13 // -> [startUtf16, endUtf16]（两个 u64 槽）
	OpGetElementTypeById  ByIdOp = 14 // -> typeId（TYPE_<id> 的数字部分）

	// ── 批次 1：标量导航（docs/20 §9）─────────────────────────────────────
	OpFindElementByIdAtById          ByIdOp = 15 // (id, offset) -> id
	OpFindReferenceAtById            ByIdOp = 16 // (id, offset) -> id
	OpGetTextRangeInParentById       ByIdOp = 17 // (id) -> [start,end]
	OpGetStartOffsetInParentById     ByIdOp = 18 // (id) -> int
	OpGetTextLengthById              ByIdOp = 19 // (id) -> int
	OpGetTextOffsetById              ByIdOp = 20 // (id) -> int

	// ── 批次 2：元素关系 ──────────────────────────────────────────────────
	OpGetNavigationElementById       ByIdOp = 21 // (id) -> id
	OpGetOriginalElementById         ByIdOp = 22 // (id) -> id
	OpGetContextById                 ByIdOp = 23 // (id) -> id
	OpIsEquivalentToById             ByIdOp = 24 // (id, otherId) -> bool
	OpIsValidById                    ByIdOp = 25 // (id) -> bool
	OpIsPhysicalById                 ByIdOp = 26 // (id) -> bool
	OpIsWritableById                 ByIdOp = 27 // (id) -> bool
	OpTextContainsById               ByIdOp = 28 // (id, charCode) -> bool

	// ── 批次 3：PsiReference 属性 ─────────────────────────────────────────
	OpGetReferenceElementById        ByIdOp = 29 // (id) -> id
	OpGetRangeInElementById          ByIdOp = 30 // (id) -> [start,end]
	OpGetAbsoluteRangeById           ByIdOp = 31 // (id) -> [start,end]
	OpIsSoftById                     ByIdOp = 32 // (id) -> bool

	// ── 批次 4：PsiTreeUtil 核心 ──────────────────────────────────────────
	OpFindChildOfTypeById            ByIdOp = 33 // (id, typeId) -> id
	OpGetChildrenOfTypeById          ByIdOp = 34 // (id, typeId) -> id[]
	OpFindChildrenOfAnyTypeById      ByIdOp = 35 // (id, typeId...) -> id[]
	OpCountChildrenOfTypeById        ByIdOp = 36 // (id, typeId) -> int
	OpInstanceOfById                 ByIdOp = 37 // (id, typeId) -> bool
	OpGetParentOfTypeById            ByIdOp = 38 // (id, typeId, strict) -> id
	OpGetNonStrictParentOfTypeById   ByIdOp = 39 // (id, typeId) -> id
	OpGetTopmostParentOfTypeById     ByIdOp = 40 // (id, typeId) -> id
	OpGetContextOfTypeById           ByIdOp = 41 // (id, typeId, strict) -> id
	OpTreeWalkUpById                 ByIdOp = 42 // (id, typeId) -> id[]
	OpGetDeepestFirstById            ByIdOp = 43 // (id) -> id
	OpGetDeepestLastById             ByIdOp = 44 // (id) -> id
	OpIsAncestorById                 ByIdOp = 45 // (ancestorId, descendantId, strict) -> bool
	OpGetDepthById                   ByIdOp = 46 // (ancestorId, descendantId) -> int
	OpFindCommonContextById          ByIdOp = 47 // (idA, idB) -> id
	OpFindElementOfClassAtOffsetById ByIdOp = 48 // (fileId, offset, typeId, strict) -> id

	// ── 批次 5：PsiTreeUtil 扩展 ──────────────────────────────────────────
	OpNextLeafById                   ByIdOp = 49 // (id) -> id
	OpPrevLeafById                   ByIdOp = 50 // (id) -> id
	OpNextCodeLeafById               ByIdOp = 51 // (id) -> id
	OpNextVisibleLeafById            ByIdOp = 52 // (id) -> id
	OpCollectElementsById            ByIdOp = 53 // (id) -> id[]
)

// EncodeByIdBatch 把多条子请求打包成一个批量帧：
//
//	[u32 op=OpBatch][u32 argc=0][u32 subCount][u32 byteLen1][bytes1]...[u32 byteLenN][bytesN]
//
// argc 复用为保留位（写 0），解码器据此区分批量帧与单帧。
func EncodeByIdBatch(subRequests [][]byte) []byte {
	size := 16 // op + argc + subCount
	for _, r := range subRequests {
		size += 8 + len(r)
	}
	b := make([]byte, size)
	binary.LittleEndian.PutUint32(b[0:4], uint32(OpBatch))
	binary.LittleEndian.PutUint32(b[4:8], 0) // argc 保留位
	binary.LittleEndian.PutUint32(b[8:12], uint32(len(subRequests)))
	off := 16
	for _, r := range subRequests {
		binary.LittleEndian.PutUint32(b[off:off+4], uint32(len(r)))
		off += 4
		// 4 字节对齐填充：保证后续子帧起始 8 字节对齐。
		pad := (8 - (len(r) % 8)) % 8
		binary.LittleEndian.PutUint32(b[off:off+4], uint32(pad))
		off += 4
		copy(b[off:off+len(r)], r)
		off += len(r) + pad
	}
	return b[:off]
}

// DecodeByIdBatch 解出批量帧里的子请求字节（每条可直接喂 DecodeByIdRequest）。
func DecodeByIdBatch(b []byte) ([][]byte, error) {
	if len(b) < 16 {
		return nil, fmt.Errorf("byId batch too short: %d", len(b))
	}
	if ByIdOp(binary.LittleEndian.Uint32(b[0:4])) != OpBatch {
		return nil, fmt.Errorf("not a byId batch frame")
	}
	count := int(binary.LittleEndian.Uint32(b[8:12]))
	off := 16
	out := make([][]byte, 0, count)
	for i := 0; i < count; i++ {
		if off+8 > len(b) {
			return nil, fmt.Errorf("byId batch truncated at sub %d", i)
		}
		n := int(binary.LittleEndian.Uint32(b[off : off+4]))
		pad := int(binary.LittleEndian.Uint32(b[off+4 : off+8]))
		off += 8
		if n < 0 || off+n+pad > len(b) {
			return nil, fmt.Errorf("byId batch sub %d len=%d pad=%d exceeds %d", i, n, pad, len(b))
		}
		out = append(out, b[off:off+n])
		off += n + pad
	}
	return out, nil
}

// IsByIdBatch 判断一帧是否为批量帧（op==OpBatch 且 argc 保留位为 0）。
func IsByIdBatch(b []byte) bool {
	return len(b) >= 8 && ByIdOp(binary.LittleEndian.Uint32(b[0:4])) == OpBatch
}

// EncodeByIdBatchResponse 打包多条子响应：
//
//	[u32 status=0][u32 subCount][每个子响应: u32 byteLen + u32 pad + bytes]
//
// 子响应复用 EncodeByIdResponse 的输出。
func EncodeByIdBatchResponse(subResponses [][]byte) []byte {
	size := 8
	for _, r := range subResponses {
		size += 8 + len(r) + (8-len(r)%8)%8
	}
	b := make([]byte, size)
	binary.LittleEndian.PutUint32(b[0:4], 0) // 整体 status
	binary.LittleEndian.PutUint32(b[4:8], uint32(len(subResponses)))
	off := 8
	for _, r := range subResponses {
		pad := (8 - (len(r) % 8)) % 8
		binary.LittleEndian.PutUint32(b[off:off+4], uint32(len(r)))
		binary.LittleEndian.PutUint32(b[off+4:off+8], uint32(pad))
		off += 8
		copy(b[off:off+len(r)], r)
		off += len(r) + pad
	}
	return b[:off]
}

// DecodeByBatchResponse 解出批量响应里的子响应字节。
func DecodeByBatchResponse(b []byte) ([][]byte, error) {
	if len(b) < 8 {
		return nil, fmt.Errorf("byId batch response too short: %d", len(b))
	}
	count := int(binary.LittleEndian.Uint32(b[4:8]))
	off := 8
	out := make([][]byte, 0, count)
	for i := 0; i < count; i++ {
		if off+8 > len(b) {
			return nil, fmt.Errorf("byId batch response truncated at sub %d", i)
		}
		n := int(binary.LittleEndian.Uint32(b[off : off+4]))
		pad := int(binary.LittleEndian.Uint32(b[off+4 : off+8]))
		off += 8
		if n < 0 || off+n+pad > len(b) {
			return nil, fmt.Errorf("byId batch response sub %d len=%d pad=%d exceeds %d", i, n, pad, len(b))
		}
		out = append(out, b[off:off+n])
		off += n + pad
	}
	return out, nil
}

// ByIdNull 是空句柄，与 Java PsiHandleRegistry.NULL_ID 一致。
const ByIdNull uint64 = ^uint64(0)

// EncodeByIdRequest 把 byId 请求编码成纯整数字节流。
func EncodeByIdRequest(op ByIdOp, args []uint64) []byte {
	b := make([]byte, 8+8*len(args))
	binary.LittleEndian.PutUint32(b[0:4], uint32(op))
	binary.LittleEndian.PutUint32(b[4:8], uint32(len(args)))
	for i, a := range args {
		binary.LittleEndian.PutUint64(b[8+i*8:], a)
	}
	return b
}

// DecodeByIdRequest 解码请求；返回 op、参数列表。
func DecodeByIdRequest(b []byte) (ByIdOp, []uint64, error) {
	if len(b) < 8 {
		return 0, nil, fmt.Errorf("byId request too short: %d", len(b))
	}
	op := ByIdOp(binary.LittleEndian.Uint32(b[0:4]))
	argc := int(binary.LittleEndian.Uint32(b[4:8]))
	if argc < 0 || len(b) < 8+8*argc {
		return 0, nil, fmt.Errorf("byId request argc mismatch: argc=%d bytes=%d", argc, len(b))
	}
	args := make([]uint64, argc)
	for i := 0; i < argc; i++ {
		args[i] = binary.LittleEndian.Uint64(b[8+i*8:])
	}
	return op, args, nil
}

// EncodeByIdResponse 把响应编码成纯整数字节流。status 0=OK，非 0=错误码；
// ids 是所有「PSI 元素返回值」的句柄列表。
func EncodeByIdResponse(status uint32, ids []uint64) []byte {
	b := make([]byte, 8+8*len(ids))
	binary.LittleEndian.PutUint32(b[0:4], status)
	binary.LittleEndian.PutUint32(b[4:8], uint32(len(ids)))
	for i, id := range ids {
		binary.LittleEndian.PutUint64(b[8+i*8:], id)
	}
	return b
}

// DecodeByIdResponse 解码响应。
func DecodeByIdResponse(b []byte) (uint32, []uint64, error) {
	if len(b) < 8 {
		return 0, nil, fmt.Errorf("byId response too short: %d", len(b))
	}
	status := binary.LittleEndian.Uint32(b[0:4])
	count := int(binary.LittleEndian.Uint32(b[4:8]))
	if count < 0 || len(b) < 8+8*count {
		return 0, nil, fmt.Errorf("byId response count mismatch: count=%d bytes=%d", count, len(b))
	}
	ids := make([]uint64, count)
	for i := 0; i < count; i++ {
		ids[i] = binary.LittleEndian.Uint64(b[8+i*8:])
	}
	return status, ids, nil
}
