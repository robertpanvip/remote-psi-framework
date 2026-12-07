// SPSC 命令环（Phase 10 第二阶段②）。
//
// 一条 ring = 16B header(head u64 + tail u64) + data[capacity]（capacity 为 2 的幂）。
//
//	head 由 producer 独占 store、consumer load-acquire；
//	tail 由 consumer 独占 store、producer load-acquire。
//
// 单生产者单消费者 => 无锁、无 CAS 竞争、跨进程崩溃安全（无进程内锁泄漏）。
//
// 帧格式：[u32 payloadLen][u32 flags][u64 requestId][payload]
//
//	payload 为 line-JSON 命令/响应（复用既有语义协议，不造新协议）。
//	可跨 data 末尾环绕（两段读写），由 head/tail 单调字节计数精确界定。
package shm

import (
	"encoding/binary"
	"sync/atomic"
	"unsafe"
)

const (
	FrameHeaderSize = 16
)

// Ring 是 arena 内一条 SPSC 字节环的视图（不持有内存，仅地址）。
type Ring struct {
	mem       []byte
	headerOff int // head@+0, tail@+8（绝对偏移）
	dataOff   int // headerOff + 16
	capacity  uint64
}

func newRing(mem []byte, headerOff int, capacity uint64) *Ring {
	return &Ring{mem: mem, headerOff: headerOff, dataOff: headerOff + FrameHeaderSize, capacity: capacity}
}

func (r *Ring) head() uint64 {
	return atomic.LoadUint64((*uint64)(unsafe.Pointer(&r.mem[r.headerOff])))
}
func (r *Ring) setHead(v uint64) {
	atomic.StoreUint64((*uint64)(unsafe.Pointer(&r.mem[r.headerOff])), v)
}
func (r *Ring) tail() uint64 {
	return atomic.LoadUint64((*uint64)(unsafe.Pointer(&r.mem[r.headerOff+8])))
}
func (r *Ring) setTail(v uint64) {
	atomic.StoreUint64((*uint64)(unsafe.Pointer(&r.mem[r.headerOff+8])), v)
}

// TryWrite 提交一帧，返回 false 表示环满（背压，调用方延迟重试）。
func (r *Ring) TryWrite(requestID uint64, payload []byte) bool {
	total := uint64(FrameHeaderSize + len(payload))
	if total > r.capacity {
		return false
	}
	head := r.head()
	tail := r.tail() // acquire：看到 consumer 已释放的空间
	if total > r.capacity-(head-tail) {
		return false
	}
	frame := make([]byte, total)
	binary.LittleEndian.PutUint32(frame[0:4], uint32(len(payload)))
	binary.LittleEndian.PutUint32(frame[4:8], 0)
	binary.LittleEndian.PutUint64(frame[8:16], requestID)
	copy(frame[FrameHeaderSize:], payload)
	r.writeBytes(head, frame)
	r.setHead(head + total) // release：帧数据在 head 更新前写完
	return true
}

// TryRead 取一帧，返回 false 表示当前无完整帧。
func (r *Ring) TryRead() (uint64, []byte, bool) {
	tail := r.tail()
	head := r.head() // acquire：看到 producer 已提交的帧
	avail := head - tail
	if avail < FrameHeaderSize {
		return 0, nil, false
	}
	var hb [FrameHeaderSize]byte
	r.readBytes(tail, hb[:])
	plen := binary.LittleEndian.Uint32(hb[0:4])
	total := uint64(FrameHeaderSize) + uint64(plen)
	if total > r.capacity || avail < total {
		return 0, nil, false // 半写或恶意长度（防御，正常 release 序下不发生）
	}
	frame := make([]byte, total)
	r.readBytes(tail, frame)
	requestID := binary.LittleEndian.Uint64(frame[8:16])
	payload := append([]byte(nil), frame[FrameHeaderSize:]...)
	r.setTail(tail + total) // release：帧已读完，空间归还 producer
	return requestID, payload, true
}

// Pending 返回可读帧数（调试/背压观测）。
func (r *Ring) Pending() uint64 { return r.head() - r.tail() }

func (r *Ring) writeBytes(pos uint64, b []byte) {
	start := int(pos & (r.capacity - 1))
	first := len(b)
	if first > int(r.capacity)-start {
		first = int(r.capacity) - start
	}
	copy(r.mem[r.dataOff+start:r.dataOff+start+first], b[:first])
	if first < len(b) {
		copy(r.mem[r.dataOff:r.dataOff+len(b)-first], b[first:])
	}
}

func (r *Ring) readBytes(pos uint64, b []byte) {
	start := int(pos & (r.capacity - 1))
	first := len(b)
	if first > int(r.capacity)-start {
		first = int(r.capacity) - start
	}
	copy(b[:first], r.mem[r.dataOff+start:r.dataOff+start+first])
	if first < len(b) {
		copy(b[first:], r.mem[r.dataOff:r.dataOff+len(b)-first])
	}
}
