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
	"time"

	"remote-psi/runtime-go/shm"
)

// ByIdClient 通过反向 SPSC 环调用 Java 侧 PsiByIdService 的 getXxxById 方法。
type ByIdClient struct {
	req  *shm.Ring
	resp *shm.Ring
	next uint64
	timeout time.Duration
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

// Call 发一条 byId 命令并等待结果。返回 status + id 列表（[u64]），
// 全程没有字符串、offset、uri、对象——Go 只拿到 id。
func (c *ByIdClient) Call(op ByIdOp, args ...uint64) (uint32, []uint64, error) {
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

// CallBatch 一次往返发送多条子命令，返回每条子命令的 [status, ids]。
// 摊薄跨进程次数：N 条命令从 N 次环往返降为 1 次。
func (c *ByIdClient) CallBatch(subRequests [][]byte) ([][2][]uint64, error) {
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
