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
