// Package snapshot 定义 Remote PSI 的二进制快照 ABI。
//
// 设计约束（与语言无关，Kotlin/Java 侧必须逐字节对齐）：
//  1. 全部 Little Endian。
//  2. 固定宽度整数；不使用 Go struct 内存布局，不共享裸指针。
//  3. 所有 offset 相对于 Snapshot 文件起始位置。
//  4. 字符串 UTF-8；文本范围 UTF-16 code unit 偏移。
//  5. 结构 8 字节对齐。
//  6. Snapshot 发布后不可变。
package snapshot

import (
	"encoding/binary"
	"fmt"
	"math"
)

const (
	// Magic 是 ASCII "RPSI" 的小端 uint64 表示，用于快速识别文件。
	Magic uint64 = 0x4953505200000001
	// ProtocolVersion 是当前 ABI 版本；任何字段变更必须递增。
	// v2：在 v1 的 16 字段之后追加 languageId/parserVersion/reserved（多语言隔离）。
	ProtocolVersion uint32 = 2
	// HeaderSize 是 SnapshotHeader 固定字节数。
	//   v1 严格 16 字段 = 120；v2 在其后追加 languageId(4)+parserVersion(4)+reserved(8)=16，
	//   合计 136。原有 16 字段偏移完全不变，nodeTableOffset 自动跟随 HeaderSize。
	HeaderSize uint32 = 136
	// NodeRecordSize 是单个 NodeRecord 固定字节数：
	//   nodeId(8)+typeId(4)+flags(4)+parent/firstChild/nextSibling(24) = 40，
	//   4 组 utf16/byte offset(16)+nameOffset/nameLength(8) = 24，合计 64。
	NodeRecordSize uint32 = 64

	FlagNone      uint32 = 0
	FlagLeaf      uint32 = 1 << 0 // 叶子节点（token）
	FlagNamed     uint32 = 1 << 1 // 具有名称
	FlagReference uint32 = 1 << 2 // 具有引用

	InvalidIndex uint64 = math.MaxUint64
)

// SnapshotHeader 是 Snapshot 的固定头部。字段顺序即磁盘布局顺序。
type SnapshotHeader struct {
	Magic            uint64
	ProtocolVersion  uint32
	HeaderSize       uint32
	SessionID        uint64
	DocumentID       uint64
	TreeID           uint64
	SnapshotID       uint64
	DocumentVersion  uint64
	RootNodeIndex    uint64
	NodeTableOffset  uint64
	NodeTableCount   uint64
	StringTableOffset uint64
	StringTableSize  uint64
	SourceTextOffset uint64
	SourceTextSize   uint64
	TotalSize        uint64
	// ---- v2 追加：多语言隔离 ----
	LanguageID    uint32 // 语言身份（1=toy）；局部 typeId 只在同 languageId 内有意义
	ParserVersion uint32 // 解析器版本；同 languageId 不同版本可有不同 typeId 语义
	Reserved      uint64 // 预留，保持 8 字节对齐
}

// EncodeHeader 以显式字节序写入，绝不依赖结构体内存布局。
func EncodeHeader(h *SnapshotHeader) []byte {
	b := make([]byte, HeaderSize)
	o := 0
	binary.LittleEndian.PutUint64(b[o:], h.Magic); o += 8
	binary.LittleEndian.PutUint32(b[o:], h.ProtocolVersion); o += 4
	binary.LittleEndian.PutUint32(b[o:], h.HeaderSize); o += 4
	binary.LittleEndian.PutUint64(b[o:], h.SessionID); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.DocumentID); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.TreeID); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.SnapshotID); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.DocumentVersion); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.RootNodeIndex); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.NodeTableOffset); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.NodeTableCount); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.StringTableOffset); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.StringTableSize); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.SourceTextOffset); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.SourceTextSize); o += 8
	binary.LittleEndian.PutUint64(b[o:], h.TotalSize); o += 8
	binary.LittleEndian.PutUint32(b[o:], h.LanguageID); o += 4
	binary.LittleEndian.PutUint32(b[o:], h.ParserVersion); o += 4
	binary.LittleEndian.PutUint64(b[o:], h.Reserved); o += 8
	return b
}

// DecodeHeader 从字节解析头部；调用方需保证 len(b) >= HeaderSize。
func DecodeHeader(b []byte) (*SnapshotHeader, error) {
	if len(b) < int(HeaderSize) {
		return nil, fmt.Errorf("header too short: %d < %d", len(b), HeaderSize)
	}
	h := &SnapshotHeader{}
	o := 0
	h.Magic = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.ProtocolVersion = binary.LittleEndian.Uint32(b[o:]); o += 4
	h.HeaderSize = binary.LittleEndian.Uint32(b[o:]); o += 4
	h.SessionID = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.DocumentID = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.TreeID = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.SnapshotID = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.DocumentVersion = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.RootNodeIndex = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.NodeTableOffset = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.NodeTableCount = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.StringTableOffset = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.StringTableSize = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.SourceTextOffset = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.SourceTextSize = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.TotalSize = binary.LittleEndian.Uint64(b[o:]); o += 8
	h.LanguageID = binary.LittleEndian.Uint32(b[o:]); o += 4
	h.ParserVersion = binary.LittleEndian.Uint32(b[o:]); o += 4
	h.Reserved = binary.LittleEndian.Uint64(b[o:]); o += 8
	return h, nil
}

// NodeRecord 是节点表中的一条记录。parent/firstChild/nextSibling 均为 Node Index
// （紧凑数组下标），而非 nodeId；nodeId 是稳定的外部身份。
type NodeRecord struct {
	NodeID           uint64
	TypeID           uint32
	Flags            uint32
	ParentIndex      uint64
	FirstChildIndex  uint64
	NextSiblingIndex uint64
	StartUTF16       uint32
	EndUTF16         uint32
	StartByte        uint32
	EndByte          uint32
	NameOffset       uint32 // 相对 StringTable 起始
	NameLength       uint32
}

func EncodeNode(n *NodeRecord) []byte {
	b := make([]byte, NodeRecordSize)
	encodeNodeTo(b, n)
	return b
}

// encodeNodeTo 把一条 NodeRecord 直接编码进调用方提供的 buffer（长度须 >= NodeRecordSize）。
// Build 在最终 buf 的节点表区段上直接调用它，省去每节点一次 64B 中间切片分配与 copy。
func encodeNodeTo(b []byte, n *NodeRecord) {
	o := 0
	binary.LittleEndian.PutUint64(b[o:], n.NodeID); o += 8
	binary.LittleEndian.PutUint32(b[o:], n.TypeID); o += 4
	binary.LittleEndian.PutUint32(b[o:], n.Flags); o += 4
	binary.LittleEndian.PutUint64(b[o:], n.ParentIndex); o += 8
	binary.LittleEndian.PutUint64(b[o:], n.FirstChildIndex); o += 8
	binary.LittleEndian.PutUint64(b[o:], n.NextSiblingIndex); o += 8
	binary.LittleEndian.PutUint32(b[o:], n.StartUTF16); o += 4
	binary.LittleEndian.PutUint32(b[o:], n.EndUTF16); o += 4
	binary.LittleEndian.PutUint32(b[o:], n.StartByte); o += 4
	binary.LittleEndian.PutUint32(b[o:], n.EndByte); o += 4
	binary.LittleEndian.PutUint32(b[o:], n.NameOffset); o += 4
	binary.LittleEndian.PutUint32(b[o:], n.NameLength); o += 4
}

func DecodeNode(b []byte) (*NodeRecord, error) {
	if len(b) < int(NodeRecordSize) {
		return nil, fmt.Errorf("node record too short: %d < %d", len(b), NodeRecordSize)
	}
	n := &NodeRecord{}
	o := 0
	n.NodeID = binary.LittleEndian.Uint64(b[o:]); o += 8
	n.TypeID = binary.LittleEndian.Uint32(b[o:]); o += 4
	n.Flags = binary.LittleEndian.Uint32(b[o:]); o += 4
	n.ParentIndex = binary.LittleEndian.Uint64(b[o:]); o += 8
	n.FirstChildIndex = binary.LittleEndian.Uint64(b[o:]); o += 8
	n.NextSiblingIndex = binary.LittleEndian.Uint64(b[o:]); o += 8
	n.StartUTF16 = binary.LittleEndian.Uint32(b[o:]); o += 4
	n.EndUTF16 = binary.LittleEndian.Uint32(b[o:]); o += 4
	n.StartByte = binary.LittleEndian.Uint32(b[o:]); o += 4
	n.EndByte = binary.LittleEndian.Uint32(b[o:]); o += 4
	n.NameOffset = binary.LittleEndian.Uint32(b[o:]); o += 4
	n.NameLength = binary.LittleEndian.Uint32(b[o:]); o += 4
	return n, nil
}
