// Package shm 实现跨进程 SharedMemory Core（Phase 10 第一阶段，Linux 原型）。
//
// 一个 arena = /dev/shm 下一个文件，布局：
//
//	GlobalHeader (256B, 小端)
//	  0  magic "RPSISHM1"
//	  8  protocolVersion = 1
//	  16 arenaSize
//	  24 slotCount
//	  32 slotStride
//	  40 dataOffset          (slot 0 的绝对偏移)
//	  48 activeSlot          (原子写；uint64 max = 无)
//	  56 publishEpoch        (每次发布 +1，原子写)
//	  64 serverPid
//	  72 heartbeatUnixMs
//	  80 cmdOffset          (命令请求环绝对偏移；0=未启用命令)
//	  88 cmdCapacity        (请求环 data 字节数，2 的幂)
//	  96 respOffset         (命令结果环绝对偏移；0=未启用命令)
//	  104 respCapacity      (结果环 data 字节数，2 的幂)
//	  112 reserved...
//	slots[dataOffset + i*slotStride]
//	  slotHeader (64B)：epoch / snapshotID / dataSize / refCount
//	  snapshot bytes (dataSize, 即 Snapshot v2 原始二进制，零协议改动)
//	command rings（可选，-commands 模式启用）：
//	  requestRing: header(16B head/tail) + data[cmdCapacity]
//	  responseRing: header(16B head/tail) + data[respCapacity]
//	  SPSC 无锁；payload = line-JSON（复用既有命令协议，零新协议）
//
// 发布协议（防撕裂读）：
//  1. Go 写 slot 数据 + slotHeader.epoch → msync → fence
//  2. Go atomic store publishEpoch+1，再 store activeSlot
//  3. Java load-acquire activeSlot → 读 slotHeader.epoch 与 GlobalHeader.publishEpoch
//     比对；不一致则重试（读方永远不会看到半写数据）。
//
// 生命周期：arena 文件由 server 正常退出时 unlink；崩溃残留由验证脚本清理
// （Linux unlink 后已映射区间仍有效，读者无感——这是 shm 载体相对固定文件的回收优势）。
package shm

import (
	"encoding/binary"
	"fmt"
	"os"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"
)

const (
	GlobalHeaderSize = 256
	SlotHeaderSize   = 64
	ProtocolVersion  = 1

	Magic     = 0x3153_5249_5350_5249 // "RPSISHM1" 的位模式（RPSISHM1 小端可见）
	NoSlot    = ^uint64(0)
	maxMapped = 1 << 30
)

// slotHeader 字段偏移。
const (
	slotOffEpoch      = 0
	slotOffSnapshotID = 8
	slotOffDataSize   = 16
	slotOffRefCount   = 24 // Java 读者原子 pin/unpin；非零 slot 禁止复用（防覆写旧代 mmap）
)
const (
	offMagic           = 0
	offProtocolVersion = 8
	offArenaSize       = 16
	offSlotCount       = 24
	offSlotStride      = 32
	offDataOffset      = 40
	offActiveSlot      = 48
	offPublishEpoch    = 56
	offServerPid       = 64
	offHeartbeat       = 72
	offCmdOffset       = 80
	offCmdCapacity     = 88
	offRespOffset      = 96
	offRespCapacity    = 104
	// ---- 反向环（Go→Java 请求 / Java→Go 响应，纯整数 byId 帧）----
	// 放在 reserved 区，旧的 Java/Go reader 不读这些字段，零回归。
	offByIdReqOffset    = 112
	offByIdReqCapacity  = 120
	offByIdRespOffset   = 128
	offByIdRespCapacity = 136
)

type Writer struct {
	path        string
	f           *os.File
	data        []byte // 整个 arena 的映射
	slotCap     uint64 // 单 slot 可容纳的最大 snapshot 字节数 = slotStride - SlotHeaderSize
	nextEpoch   uint64
	cmdRing     *Ring // 可选：Java→Go 请求环（line-JSON 文档命令）
	respRing    *Ring // 可选：Go→Java 结果环
	byIdReqRing  *Ring // 可选：Go→Java byId 请求环（纯整数帧）
	byIdRespRing *Ring // 可选：Java→Go byId 结果环（纯整数帧）
}

// nextPow2 返回 >= v 的最小 2 的幂（命令环 data 容量必须 2 的幂，Ring 用掩码取模）。
func nextPow2(v uint64) uint64 {
	if v == 0 {
		return 1
	}
	v--
	v |= v >> 1
	v |= v >> 2
	v |= v >> 4
	v |= v >> 8
	v |= v >> 16
	v |= v >> 32
	return v + 1
}

// CreateArena 创建无命令环的 arena（旧调用零改动，行为与 Phase 10 一阶段完全一致）。
func CreateArena(path string, slotCount int, maxSnapshotBytes int) (*Writer, error) {
	return CreateArenaWithCommands(path, slotCount, maxSnapshotBytes, 0)
}

// CreateArenaWithCommands 创建 arena；cmdCapacity>0 时在 slot 区之后追加一对 SPSC 命令环。
// 请求/结果环容量相同，取 >=cmdCapacity 的 2 的幂。
func CreateArenaWithCommands(path string, slotCount int, maxSnapshotBytes int, cmdCapacity int) (*Writer, error) {
	if slotCount <= 0 || maxSnapshotBytes <= 0 {
		return nil, fmt.Errorf("invalid arena params: slots=%d max=%d", slotCount, maxSnapshotBytes)
	}
	page := uint64(os.Getpagesize())
	stride := (uint64(maxSnapshotBytes) + SlotHeaderSize + page - 1) / page * page
	dataOff := uint64(GlobalHeaderSize)
	arenaSize := dataOff + uint64(slotCount)*stride
	var cmdCap uint64
	var cmdOff, respOff uint64
	if cmdCapacity > 0 {
		cmdCap = nextPow2(uint64(cmdCapacity))
		if cmdCap < FrameHeaderSize+64 { // 至少容纳帧头 + 最小命令
			cmdCap = FrameHeaderSize + 64
			cmdCap = nextPow2(cmdCap)
		}
		cmdOff = dataOff + uint64(slotCount)*stride
		respOff = cmdOff + FrameHeaderSize + cmdCap
		arenaSize = respOff + FrameHeaderSize + cmdCap
	}
	if arenaSize > maxMapped {
		return nil, fmt.Errorf("arena too large: %d", arenaSize)
	}
	f, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE|os.O_TRUNC, 0o644)
	if err != nil {
		return nil, err
	}
	if err := f.Truncate(int64(arenaSize)); err != nil {
		f.Close()
		return nil, err
	}
	data, err := syscall.Mmap(int(f.Fd()), 0, int(arenaSize), syscall.PROT_READ|syscall.PROT_WRITE, syscall.MAP_SHARED)
	if err != nil {
		f.Close()
		return nil, fmt.Errorf("mmap arena: %w", err)
	}
	putU64(data, offMagic, Magic)
	putU64(data, offProtocolVersion, ProtocolVersion)
	putU64(data, offArenaSize, arenaSize)
	putU64(data, offSlotCount, uint64(slotCount))
	putU64(data, offSlotStride, stride)
	putU64(data, offDataOffset, dataOff)
	putU64(data, offActiveSlot, NoSlot)
	putU64(data, offPublishEpoch, 0)
	putU64(data, offServerPid, uint64(os.Getpid()))
	putU64(data, offHeartbeat, nowMs())
	var cmdRing, respRing *Ring
	if cmdCap > 0 {
		putU64(data, offCmdOffset, cmdOff)
		putU64(data, offCmdCapacity, cmdCap)
		putU64(data, offRespOffset, respOff)
		putU64(data, offRespCapacity, cmdCap)
		// ring header 的 head/tail 初始为 0（make/map 已清零，显式置位便于审计）
		putU64(data, int(cmdOff), 0)
		putU64(data, int(cmdOff)+8, 0)
		putU64(data, int(respOff), 0)
		putU64(data, int(respOff)+8, 0)
		cmdRing = newRing(data, int(cmdOff), cmdCap)
		respRing = newRing(data, int(respOff), cmdCap)
	} else {
		putU64(data, offCmdOffset, 0)
		putU64(data, offCmdCapacity, 0)
		putU64(data, offRespOffset, 0)
		putU64(data, offRespCapacity, 0)
	}
	if err := msync(data); err != nil {
		syscall.Munmap(data)
		f.Close()
		return nil, err
	}
	return &Writer{path: path, f: f, data: data, slotCap: stride - SlotHeaderSize,
		cmdRing: cmdRing, respRing: respRing}, nil
}

// CreateArenaWithById 创建带「反向 byId 环」的 arena：
//   - 现有文档环 cmdOffset/respOffset（Java→Go 请求 / Go→Java 响应，line-JSON）
//   - 新增反向环 byIdReq/resp（Go→Java 请求 / Java→Go 响应，纯整数 uint64 帧）
//
// 后者服务于「Java 建原生 PSI 树 + Go 通过 getXxxById 操作同一棵树」：
// Go 写纯整数 (op,argc,args...) → Java 查 PsiHandleRegistry 执行 → 写回 id[]。
// 新增字段写在 GlobalHeader reserved 区（112+），旧 reader 不读，零回归。
func CreateArenaWithById(path string, slotCount int, maxSnapshotBytes int, cmdCapacity int) (*Writer, error) {
	if slotCount <= 0 || maxSnapshotBytes <= 0 || cmdCapacity <= 0 {
		return nil, fmt.Errorf("invalid arena params: slots=%d max=%d cap=%d", slotCount, maxSnapshotBytes, cmdCapacity)
	}
	page := uint64(os.Getpagesize())
	stride := (uint64(maxSnapshotBytes) + SlotHeaderSize + page - 1) / page * page
	dataOff := uint64(GlobalHeaderSize)
	cap := nextPow2(uint64(cmdCapacity))
	if cap < FrameHeaderSize+64 {
		cap = nextPow2(FrameHeaderSize + 64)
	}
	cmdOff := dataOff + uint64(slotCount)*stride
	respOff := cmdOff + FrameHeaderSize + cap
	byIdReqOff := respOff + FrameHeaderSize + cap
	byIdRespOff := byIdReqOff + FrameHeaderSize + cap
	arenaSize := byIdRespOff + FrameHeaderSize + cap
	if arenaSize > maxMapped {
		return nil, fmt.Errorf("arena too large: %d", arenaSize)
	}
	f, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE|os.O_TRUNC, 0o644)
	if err != nil {
		return nil, err
	}
	if err := f.Truncate(int64(arenaSize)); err != nil {
		f.Close()
		return nil, err
	}
	data, err := syscall.Mmap(int(f.Fd()), 0, int(arenaSize), syscall.PROT_READ|syscall.PROT_WRITE, syscall.MAP_SHARED)
	if err != nil {
		f.Close()
		return nil, fmt.Errorf("mmap arena: %w", err)
	}
	putU64(data, offMagic, Magic)
	putU64(data, offProtocolVersion, ProtocolVersion)
	putU64(data, offArenaSize, arenaSize)
	putU64(data, offSlotCount, uint64(slotCount))
	putU64(data, offSlotStride, stride)
	putU64(data, offDataOffset, dataOff)
	putU64(data, offActiveSlot, NoSlot)
	putU64(data, offPublishEpoch, 0)
	putU64(data, offServerPid, uint64(os.Getpid()))
	putU64(data, offHeartbeat, nowMs())
	// 文档环（Java→Go）
	putU64(data, offCmdOffset, cmdOff)
	putU64(data, offCmdCapacity, cap)
	putU64(data, offRespOffset, respOff)
	putU64(data, offRespCapacity, cap)
	// 反向 byId 环（Go→Java）
	putU64(data, offByIdReqOffset, byIdReqOff)
	putU64(data, offByIdReqCapacity, cap)
	putU64(data, offByIdRespOffset, byIdRespOff)
	putU64(data, offByIdRespCapacity, cap)
	for _, o := range []uint64{cmdOff, respOff, byIdReqOff, byIdRespOff} {
		putU64(data, int(o), 0)
		putU64(data, int(o)+8, 0)
	}
	if err := msync(data); err != nil {
		syscall.Munmap(data)
		f.Close()
		return nil, err
	}
	return &Writer{
		path: path, f: f, data: data, slotCap: stride - SlotHeaderSize,
		cmdRing:      newRing(data, int(cmdOff), cap),
		respRing:     newRing(data, int(respOff), cap),
		byIdReqRing:  newRing(data, int(byIdReqOff), cap),
		byIdRespRing: newRing(data, int(byIdRespOff), cap),
	}, nil
}

// ByIdRequestRing 返回反向 byId 请求环（Go 写 / Java 读）；未启用返回 nil。
func (w *Writer) ByIdRequestRing() *Ring { return w.byIdReqRing }

// ByIdResponseRing 返回反向 byId 结果环（Java 写 / Go 读）；未启用返回 nil。
func (w *Writer) ByIdResponseRing() *Ring { return w.byIdRespRing }

// CommandsEnabled 返回本 arena 是否启用了命令环。
func (w *Writer) CommandsEnabled() bool { return w.cmdRing != nil }

// SlotCount 返回 arena 的 slot 数（命令发布轮转用）。
func (w *Writer) SlotCount() uint64 {
	return binary.LittleEndian.Uint64(w.data[offSlotCount:])
}

// CommandRing 返回请求环（未启用返回 nil）。
func (w *Writer) CommandRing() *Ring { return w.cmdRing }

// ResponseRing 返回结果环（未启用返回 nil）。
func (w *Writer) ResponseRing() *Ring { return w.respRing }

// Publish 把一份 Snapshot v2 二进制写入 slot 并原子发布。
//
// 轮转策略由调用方给出 preferred slot；本方法从 preferred 起扫描，
// 只选择 refCount==0 的 slot（Java 读者 pin 住的 slot 绝不覆写——
// 否则旧 Reader 的 mmap 内容会被静默篡改）。全部 slot 被 pin 时明确失败。
func (w *Writer) Publish(preferred uint64, snapshotID uint64, snap []byte) (uint64, error) {
	n := binary.LittleEndian.Uint64(w.data[offSlotCount:])
	if uint64(len(snap)) > w.slotCap {
		return 0, fmt.Errorf("snapshot %d bytes exceeds slot capacity %d", len(snap), w.slotCap)
	}
	stride := binary.LittleEndian.Uint64(w.data[offSlotStride:])
	dataOff := binary.LittleEndian.Uint64(w.data[offDataOffset:])

	var base uint64
	found := false
	for k := uint64(0); k < n; k++ {
		i := (preferred + k) % n
		b := dataOff + i*stride
		if atomic.LoadUint64((*uint64)(unsafe.Pointer(&w.data[b+slotOffRefCount]))) == 0 {
			base, found = b, true
			preferred = i
			break
		}
	}
	if !found {
		return 0, fmt.Errorf("all %d slots pinned by readers; cannot publish snapshot %d", n, snapshotID)
	}

	// 1. 写 slot 数据与 header（此刻对读者还不可见：activeSlot 未指向这里）
	w.nextEpoch++
	slotEpoch := w.nextEpoch
	copy(w.data[base+SlotHeaderSize:], snap)
	putU64(w.data[base:base+8], slotOffEpoch, slotEpoch)
	putU64(w.data[base:base+8], slotOffSnapshotID, snapshotID)
	putU64(w.data[base:base+8], slotOffDataSize, uint64(len(snap)))
	// refCount 保持 0（只有读者改它；Go 发布只在确认 0 后使用此 slot）
	if err := msync(w.data); err != nil {
		return 0, err
	}
	// 2. 原子发布：先 epoch 再 activeSlot（发布序），读者 load-acquire 校验
	atomic.StoreUint64((*uint64)(unsafe.Pointer(&w.data[offPublishEpoch])), slotEpoch)
	atomic.StoreUint64((*uint64)(unsafe.Pointer(&w.data[offActiveSlot])), preferred)
	return preferred, nil
}

// Heartbeat 更新心跳时间戳（读方据此判断 server 是否存活）。
func (w *Writer) Heartbeat() {
	putU64(w.data, offHeartbeat, nowMs())
}

// Unlink 在所有读者关闭前移除 arena 文件：Linux unlink 后已建立映射仍有效，
// 新读者无法 open，旧读者继续读到unlink前内容。正常退出时调用。
func (w *Writer) Unlink() error {
	err := os.Remove(w.path)
	msync(w.data)
	return err
}

// Close 解除映射并关闭文件（不 unlink）。
func (w *Writer) Close() error {
	if err := msync(w.data); err != nil {
		return err
	}
	if err := syscall.Munmap(w.data); err != nil {
		return err
	}
	w.data = nil
	return w.f.Close()
}

// AtomicActiveSlot 读 GlobalHeader.activeSlot（供测试/调试）。
func (w *Writer) AtomicActiveSlot() uint64 {
	return atomic.LoadUint64((*uint64)(unsafe.Pointer(&w.data[offActiveSlot])))
}

func putU64(b []byte, off int, v uint64) { binary.LittleEndian.PutUint64(b[off:off+8], v) }

// msync 落盘映射区间（Linux syscall 直接调用；syscall 包未封装 SYS_MSYNC）。
const msSync = 0x4 // linux MS_SYNC

func msync(b []byte) error {
	if len(b) == 0 {
		return nil
	}
	_, _, errno := syscall.Syscall(syscall.SYS_MSYNC,
		uintptr(unsafe.Pointer(&b[0])), uintptr(len(b)), uintptr(msSync))
	if errno != 0 {
		return fmt.Errorf("msync: %w", errno)
	}
	return nil
}

func nowMs() uint64 { return uint64(time.Now().UnixMilli()) }
