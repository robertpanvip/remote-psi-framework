// Package semantic — 反向 byId 命令客户端（Go 侧）。
//
// 用户锁定架构：Java 建原生 PSI 树（PsiBuilder 消费 Go 事件），Go 通过
// getXxxById 命令操作同一棵树。本客户端从 arena 的反向 byId 环发纯整数请求、
// 收纯整数 id 响应——完整闭合「Go 只传 id、只收 id」。
//
// 请求环：Go 写(TRY_WRITE) / Java 读；响应环：Java 写 / Go 读。
// 帧里就是 byid_protocol.go 的 EncodeByIdRequest/EncodeByIdResponse 字节流。
package semantic

import (
	"encoding/binary"
	"fmt"
	"sync/atomic"
	"time"

	"remote-psi/runtime-go/shm"
)

// ByIdClient 通过反向 SPSC 环调用 Java 侧 PsiByIdService 的 getXxxById 方法。
// 绑定 LocalTreeView 后，结构 op 在本地 O(1) 短路（零 IPC）；
// 语义 op（resolve/references/isReferenceTo/findReferenceAt）若视图还绑定了 Go
// 符号表（BindSymbols），也在本地短路；未绑定时回退跨进程问 Kotlin（保留 fallback）。
type ByIdClient struct {
	req  *shm.Ring
	resp *shm.Ring
	next uint64
	timeout time.Duration

	// local 是当前 Snapshot 的本地结构投影。换代时整体替换（BindLocalTree），
	// 旧视图引用被丢弃，绝不并存使用。atomic.Pointer 保证并发读安全。
	local atomic.Pointer[LocalTreeView]
}

// NewByIdClient 用 arena 的反向环构造客户端。两环任一为 nil 返回错误。
func NewByIdClient(req, resp *shm.Ring, timeout time.Duration) (*ByIdClient, error) {
	if req == nil || resp == nil {
		return nil, fmt.Errorf("byId rings not enabled (req=%v resp=%v)", req != nil, resp != nil)
	}
	if timeout <= 0 {
		timeout = time.Second
	}
	return &ByIdClient{req: req, resp: resp, next: 1, timeout: timeout}, nil
}

// BindLocalTree 绑定当前 Snapshot 的本地结构投影，开启结构查询本地短路。
// 传 nil 解绑（退回全跨进程）。换代时调用方用新 Snapshot 构造的视图整体替换——
// 旧视图引用随即失效，不会被并存使用。
func (c *ByIdClient) BindLocalTree(view *LocalTreeView) {
	if view == nil {
		c.local.Store(nil)
	} else {
		c.local.Store(view)
	}
}

// LocalTree 返回当前绑定的本地视图（可能为 nil）。
func (c *ByIdClient) LocalTree() *LocalTreeView { return c.local.Load() }

// Call 发一条 byId 命令并等待结果。返回 status + id 列表（[u64]），
// 全程没有字符串、offset、uri、对象——Go 只拿到 id。
// 若已绑定本地视图且 op 可本地回答，直接读本地数组返回，零 IPC。
func (c *ByIdClient) Call(op ByIdOp, args ...uint64) (uint32, []uint64, error) {
	if view := c.local.Load(); view != nil && op != OpBatch {
		// 结构 op 恒本地；语义 op 仅在绑定符号表时本地，否则回退跨进程。
		if LocalCapable(op) {
			if ids, ok := view.localCall(op, args); ok {
				return 0, ids, nil
			}
		} else if SemanticCapable(op) && view.HasSymbols() {
			if ids, ok := view.localSemanticCall(op, args); ok {
				return 0, ids, nil
			}
		}
	}
	reqID := c.next
	c.next++
	payload := EncodeByIdRequest(op, args)
	deadline := time.Now().Add(c.timeout)

	// 1. 写请求环（满则退避，超时报错）
	for !c.req.TryWrite(reqID, payload) {
		if time.Now().After(deadline) {
			return 0, nil, fmt.Errorf("byId request ring full (timeout %s)", c.timeout)
		}
		time.Sleep(50 * time.Microsecond)
	}

	// 2. 轮询结果环，按 requestID 匹配（SPSC，正常一请求一响应）
	for {
		id, respPayload, ok := c.resp.TryRead()
		if ok {
			status, ids, err := DecodeByIdResponse(respPayload)
			if err != nil {
				return 0, nil, fmt.Errorf("decode byId response: %w", err)
			}
			if id == reqID {
				return status, ids, nil
			}
			// 非本请求的响应：SPSC 下不应发生；丢弃并继续（防御）
		}
		if time.Now().After(deadline) {
			return 0, nil, fmt.Errorf("byId response timeout (requestId=%d, %s)", reqID, c.timeout)
		}
		time.Sleep(50 * time.Microsecond)
	}
}

// CallParent 便捷封装：getParentById(id) -> id。
func (c *ByIdClient) CallParent(id uint64) (uint64, error) {
	status, ids, err := c.Call(OpGetParentById, id)
	if err != nil {
		return ByIdNull, err
	}
	if status != 0 || len(ids) == 0 {
		return ByIdNull, nil
	}
	return ids[0], nil
}

// CallResolve 便捷封装：resolveById(id) -> id。
func (c *ByIdClient) CallResolve(id uint64) (uint64, error) {
	status, ids, err := c.Call(OpResolveById, id)
	if err != nil {
		return ByIdNull, err
	}
	if status != 0 || len(ids) == 0 {
		return ByIdNull, nil
	}
	return ids[0], nil
}

// CallGetReferences 便捷封装：getReferencesById(id) -> id[]。
func (c *ByIdClient) CallGetReferences(id uint64) ([]uint64, error) {
	return c.callIds(OpGetReferencesById, id)
}

// CallChildren 便捷封装：getChildrenById(id) -> id[]。
func (c *ByIdClient) CallChildren(id uint64) ([]uint64, error) {
	status, ids, err := c.Call(OpGetChildrenById, id)
	if err != nil {
		return nil, err
	}
	if status != 0 {
		return nil, nil
	}
	return ids, nil
}

// CallTextRange 便捷封装：getTextRangeById(id) -> [startUtf16, endUtf16]。
func (c *ByIdClient) CallTextRange(id uint64) (uint64, uint64, error) {
	status, ids, err := c.Call(OpGetTextRangeById, id)
	if err != nil || status != 0 || len(ids) < 2 {
		return 0, 0, err
	}
	return ids[0], ids[1], nil
}

// CallElementType 便捷封装：getElementTypeIdById(id) -> typeId。
func (c *ByIdClient) CallElementType(id uint64) (uint64, error) {
	status, ids, err := c.Call(OpGetElementTypeById, id)
	if err != nil || status != 0 || len(ids) < 1 {
		return 0, err
	}
	return ids[0], nil
}

// ── PSI API 覆盖矩阵补齐（docs/20 §9 批次 1–5）──────────────────────────
// 通用便捷封装：所有方法返回纯整数（id / int / bool / [start,end] / id[]）。

// callOne 发一条命令并取第一个 u64 槽（id / 标量 / bool 用）。
func (c *ByIdClient) callOne(op ByIdOp, args ...uint64) (uint64, error) {
	status, ids, err := c.Call(op, args...)
	if err != nil || status != 0 || len(ids) == 0 {
		return ByIdNull, err
	}
	return ids[0], nil
}

// callBool 取 bool 槽（1=true, 0=false）。
func (c *ByIdClient) callBool(op ByIdOp, args ...uint64) (bool, error) {
	v, err := c.callOne(op, args...)
	return v == 1, err
}

// callRange 取两个 u64 槽（TextRange）。
func (c *ByIdClient) callRange(op ByIdOp, args ...uint64) (uint64, uint64, error) {
	status, ids, err := c.Call(op, args...)
	if err != nil || status != 0 || len(ids) < 2 {
		return 0, 0, err
	}
	return ids[0], ids[1], nil
}

// callIds 取 id 列表。
func (c *ByIdClient) callIds(op ByIdOp, args ...uint64) ([]uint64, error) {
	status, ids, err := c.Call(op, args...)
	if err != nil || status != 0 {
		return nil, err
	}
	return ids, nil
}

// 批次 1：标量导航。
func (c *ByIdClient) CallFindElementByIdAt(id, offset uint64) (uint64, error) {
	return c.callOne(OpFindElementByIdAtById, id, offset)
}
func (c *ByIdClient) CallFindReferenceAt(id, offset uint64) (uint64, error) {
	return c.callOne(OpFindReferenceAtById, id, offset)
}
func (c *ByIdClient) CallTextRangeInParent(id uint64) (uint64, uint64, error) {
	return c.callRange(OpGetTextRangeInParentById, id)
}
func (c *ByIdClient) CallStartOffsetInParent(id uint64) (uint64, error) {
	return c.callOne(OpGetStartOffsetInParentById, id)
}
func (c *ByIdClient) CallTextLength(id uint64) (uint64, error) {
	return c.callOne(OpGetTextLengthById, id)
}
func (c *ByIdClient) CallTextOffset(id uint64) (uint64, error) {
	return c.callOne(OpGetTextOffsetById, id)
}

// 批次 2：元素关系。
func (c *ByIdClient) CallNavigationElement(id uint64) (uint64, error) {
	return c.callOne(OpGetNavigationElementById, id)
}
func (c *ByIdClient) CallOriginalElement(id uint64) (uint64, error) {
	return c.callOne(OpGetOriginalElementById, id)
}
func (c *ByIdClient) CallContext(id uint64) (uint64, error) {
	return c.callOne(OpGetContextById, id)
}
func (c *ByIdClient) CallIsEquivalentTo(id, other uint64) (bool, error) {
	return c.callBool(OpIsEquivalentToById, id, other)
}
func (c *ByIdClient) CallIsValid(id uint64) (bool, error) {
	return c.callBool(OpIsValidById, id)
}
func (c *ByIdClient) CallIsPhysical(id uint64) (bool, error) {
	return c.callBool(OpIsPhysicalById, id)
}
func (c *ByIdClient) CallIsWritable(id uint64) (bool, error) {
	return c.callBool(OpIsWritableById, id)
}
func (c *ByIdClient) CallTextContains(id, charCode uint64) (bool, error) {
	return c.callBool(OpTextContainsById, id, charCode)
}

// 批次 3：PsiReference 属性。
func (c *ByIdClient) CallReferenceElement(id uint64) (uint64, error) {
	return c.callOne(OpGetReferenceElementById, id)
}
func (c *ByIdClient) CallRangeInElement(id uint64) (uint64, uint64, error) {
	return c.callRange(OpGetRangeInElementById, id)
}
func (c *ByIdClient) CallAbsoluteRange(id uint64) (uint64, uint64, error) {
	return c.callRange(OpGetAbsoluteRangeById, id)
}
func (c *ByIdClient) CallIsSoft(id uint64) (bool, error) {
	return c.callBool(OpIsSoftById, id)
}

// 批次 4：PsiTreeUtil 核心。
func (c *ByIdClient) CallFindChildOfType(id, typeID uint64) (uint64, error) {
	return c.callOne(OpFindChildOfTypeById, id, typeID)
}
func (c *ByIdClient) CallChildrenOfType(id, typeID uint64) ([]uint64, error) {
	return c.callIds(OpGetChildrenOfTypeById, id, typeID)
}
func (c *ByIdClient) CallFindChildrenOfAnyType(id uint64, typeIDs ...uint64) ([]uint64, error) {
	return c.callIds(OpFindChildrenOfAnyTypeById, append([]uint64{id}, typeIDs...)...)
}
func (c *ByIdClient) CallCountChildrenOfType(id, typeID uint64) (uint64, error) {
	return c.callOne(OpCountChildrenOfTypeById, id, typeID)
}
func (c *ByIdClient) CallInstanceOf(id, typeID uint64) (bool, error) {
	return c.callBool(OpInstanceOfById, id, typeID)
}
func (c *ByIdClient) CallParentOfType(id, typeID uint64, strict bool) (uint64, error) {
	var s uint64
	if strict {
		s = 1
	}
	return c.callOne(OpGetParentOfTypeById, id, typeID, s)
}
func (c *ByIdClient) CallNonStrictParentOfType(id, typeID uint64) (uint64, error) {
	return c.callOne(OpGetNonStrictParentOfTypeById, id, typeID)
}
func (c *ByIdClient) CallTopmostParentOfType(id, typeID uint64) (uint64, error) {
	return c.callOne(OpGetTopmostParentOfTypeById, id, typeID)
}
func (c *ByIdClient) CallContextOfType(id, typeID uint64, strict bool) (uint64, error) {
	var s uint64
	if strict {
		s = 1
	}
	return c.callOne(OpGetContextOfTypeById, id, typeID, s)
}
func (c *ByIdClient) CallTreeWalkUp(id, typeID uint64) ([]uint64, error) {
	return c.callIds(OpTreeWalkUpById, id, typeID)
}
func (c *ByIdClient) CallDeepestFirst(id uint64) (uint64, error) {
	return c.callOne(OpGetDeepestFirstById, id)
}
func (c *ByIdClient) CallDeepestLast(id uint64) (uint64, error) {
	return c.callOne(OpGetDeepestLastById, id)
}
func (c *ByIdClient) CallIsAncestor(ancestor, descendant uint64, strict bool) (bool, error) {
	var s uint64
	if strict {
		s = 1
	}
	return c.callBool(OpIsAncestorById, ancestor, descendant, s)
}
func (c *ByIdClient) CallDepth(ancestor, descendant uint64) (uint64, error) {
	return c.callOne(OpGetDepthById, ancestor, descendant)
}
func (c *ByIdClient) CallCommonContext(idA, idB uint64) (uint64, error) {
	return c.callOne(OpFindCommonContextById, idA, idB)
}
func (c *ByIdClient) CallFindElementOfClassAtOffset(file, offset, typeID uint64, strict bool) (uint64, error) {
	var s uint64
	if strict {
		s = 1
	}
	return c.callOne(OpFindElementOfClassAtOffsetById, file, offset, typeID, s)
}

// 批次 5：PsiTreeUtil 扩展。
func (c *ByIdClient) CallNextLeaf(id uint64) (uint64, error) {
	return c.callOne(OpNextLeafById, id)
}
func (c *ByIdClient) CallPrevLeaf(id uint64) (uint64, error) {
	return c.callOne(OpPrevLeafById, id)
}
func (c *ByIdClient) CallNextCodeLeaf(id uint64) (uint64, error) {
	return c.callOne(OpNextCodeLeafById, id)
}
func (c *ByIdClient) CallNextVisibleLeaf(id uint64) (uint64, error) {
	return c.callOne(OpNextVisibleLeafById, id)
}
func (c *ByIdClient) CallCollectElements(id uint64) ([]uint64, error) {
	return c.callIds(OpCollectElementsById, id)
}

// CallBatch 一次往返发送多条子命令，返回每条子命令的 [status, ids]。
// 摊薄跨进程次数：N 条命令从 N 次环往返降为 1 次。
// 绑定了本地视图时，逐条分流——可本地的子命令直接答，仅不可本地的打包跨进程。
func (c *ByIdClient) CallBatch(subRequests [][]byte) ([][2][]uint64, error) {
	view := c.local.Load()
	if view == nil {
		return c.callBatchRemote(subRequests)
	}

	// 逐条分流：本地命中的直接算，其余收集成远程子帧，保持原顺序回填。
	out := make([][2][]uint64, len(subRequests))
	remoteIdx := make([]int, 0, len(subRequests))
	remoteSubs := make([][]byte, 0, len(subRequests))
	for i, sub := range subRequests {
		op, args, err := DecodeByIdRequest(sub)
		if err == nil && op != OpBatch {
			if LocalCapable(op) {
				if ids, ok := view.localCall(op, args); ok {
					out[i] = [2][]uint64{{0}, ids}
					continue
				}
			} else if SemanticCapable(op) && view.HasSymbols() {
				if ids, ok := view.localSemanticCall(op, args); ok {
					out[i] = [2][]uint64{{0}, ids}
					continue
				}
			}
		}
		remoteIdx = append(remoteIdx, i)
		remoteSubs = append(remoteSubs, sub)
	}
	if len(remoteSubs) > 0 {
		remoteOut, err := c.callBatchRemote(remoteSubs)
		if err != nil {
			return nil, err
		}
		for j, result := range remoteOut {
			out[remoteIdx[j]] = result
		}
	}
	return out, nil
}

// callBatchRemote 把一批子命令原样打包跨进程（无本地短路）。
func (c *ByIdClient) callBatchRemote(subRequests [][]byte) ([][2][]uint64, error) {
	reqID := c.next
	c.next++
	payload := EncodeByIdBatch(subRequests)
	deadline := time.Now().Add(c.timeout)

	for !c.req.TryWrite(reqID, payload) {
		if time.Now().After(deadline) {
			return nil, fmt.Errorf("byId batch request ring full (timeout %s)", c.timeout)
		}
		time.Sleep(50 * time.Microsecond)
	}
	for {
		id, respPayload, ok := c.resp.TryRead()
		if ok && id == reqID {
			// 响应是批量帧：[u32 status][u32 byteLen][子响应...]
			if len(respPayload) < 8 {
				return nil, fmt.Errorf("byId batch response too short")
			}
			if binary.LittleEndian.Uint32(respPayload[0:4]) != 0 {
				return nil, fmt.Errorf("byId batch response status != 0")
			}
			subBytes, err := DecodeByBatchResponse(respPayload)
			if err != nil {
				return nil, err
			}
			out := make([][2][]uint64, len(subBytes))
			for i, sb := range subBytes {
				st, ids, err := DecodeByIdResponse(sb)
				if err != nil {
					return nil, fmt.Errorf("batch sub %d: %w", i, err)
				}
				statusIDs := make([]uint64, 1, len(ids)+1)
				statusIDs[0] = uint64(st)
				out[i] = [2][]uint64{statusIDs, ids}
			}
			return out, nil
		}
		if time.Now().After(deadline) {
			return nil, fmt.Errorf("byId batch response timeout (requestId=%d, %s)", reqID, c.timeout)
		}
		time.Sleep(50 * time.Microsecond)
	}
}
