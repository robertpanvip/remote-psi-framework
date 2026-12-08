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
)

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
