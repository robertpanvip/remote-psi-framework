package snapshot

import (
	"fmt"
	"math/bits"
	"os"
	"path/filepath"
	"unicode/utf16"
)

// idIndex 是 nodeId -> 紧凑下标的开放寻址哈希表，键为稀疏 uint64（FNV/路径哈希），
// 无法按值做数组直索引。相比 map[uint64]uint64：桶数组一次预分配（负载因子 <= 0.5，
// 探测链短），无 bucket 链指针追逐、无 evacuate 搬迁、无 hash 的 interface 派发。
// used 独立标记空槽，避免用 key 值（可能为 0 或 MaxUint64）做哨兵。
type idIndex struct {
	keys  []uint64
	vals  []uint64
	used  []bool
	mask  uint64 // cap-1
	shift uint64 // 64 - log2(cap)，取乘法高位作初始桶
}

const goldenUint64 = uint64(0x9E3779B97F4A7C15)

func newIDIndex(n int) *idIndex {
	cap := uint64(1)
	for cap < uint64(n)*2 { // 负载因子 <= 0.5，线性探测平均 < 1.5 次
		cap <<= 1
	}
	return &idIndex{
		keys:  make([]uint64, cap),
		vals:  make([]uint64, cap),
		used:  make([]bool, cap),
		mask:  cap - 1,
		shift: 64 - uint64(bits.TrailingZeros64(cap)),
	}
}

// put 插入 key->val；key 已存在时返回 false。
func (t *idIndex) put(key, val uint64) bool {
	i := (key * goldenUint64) >> t.shift
	for t.used[i] {
		if t.keys[i] == key {
			return false
		}
		i = (i + 1) & t.mask
	}
	t.used[i] = true
	t.keys[i] = key
	t.vals[i] = val
	return true
}

// get 查 key 对应的 val；不存在时 ok=false。
func (t *idIndex) get(key uint64) (uint64, bool) {
	i := (key * goldenUint64) >> t.shift
	for t.used[i] {
		if t.keys[i] == key {
			return t.vals[i], true
		}
		i = (i + 1) & t.mask
	}
	return 0, false
}

// LogicalNode 是构建阶段的逻辑节点。nodeId 由上游（稳定 ID 分配器）产生，
// 与它在数组中的位置无关；这正是节点身份稳定的基础。
type LogicalNode struct {
	NodeID   uint64
	TypeID   uint32
	Flags    uint32
	ParentID uint64 // 父节点 nodeId；根节点用 0 表示无父
	Name     string
	StartByte uint32 // UTF-8 字节偏移
	EndByte   uint32
	// StartUTF16/EndUTF16 若不填，则由 Builder 从 sourceText 自动推导
	StartUTF16 uint32
	EndUTF16   uint32
	// 若 sourceText 为空片段，可显式指定 UTF16 偏移（用于无需取文本的节点）
	ExplicitUTF16 bool
}

// 语言身份常量：局部 typeId 只在同一 LanguageID 内有意义。
// 新增语言时分配新 ID，并在 Java 侧按 (languageId, typeId) 分派 PSI 类。
const (
	LanguageIDUnknown uint32 = 0
	LanguageIDToy     uint32 = 1 // 内置玩具语言（验证协议用）
)

// BuilderInput 是一次快照构建的全部输入。
type BuilderInput struct {
	SessionID       uint64
	DocumentID      uint64
	TreeID          uint64
	SnapshotID      uint64
	DocumentVersion uint64
	SourceText      string // UTF-8
	Nodes           []LogicalNode
	LanguageID      uint32 // 0 时默认 LanguageIDToy
	ParserVersion   uint32 // 0 时默认 1
}

// Build 把逻辑节点编码成完整 Snapshot 字节。布局：
//
//	[Header 120B][NodeTable N*64B][StringTable][SourceText]
//
// StringTable 是去重后的 UTF-8 字符串池；节点 nameOffset/nameLength 指向其中。
func Build(in *BuilderInput) ([]byte, error) {
	nodes := in.Nodes
	if len(nodes) == 0 {
		return nil, fmt.Errorf("empty node table")
	}

	// nodeId -> index（紧凑数组下标）。稀疏 uint64 键用预分配桶的开放寻址表。
	idToIndex := newIDIndex(len(nodes))
	for i, n := range nodes {
		if !idToIndex.put(n.NodeID, uint64(i)) {
			return nil, fmt.Errorf("duplicate nodeId %d", n.NodeID)
		}
	}

	// 构造 string table（按首次出现顺序去重）
	stringPool := make([]byte, 0)
	nameOffset := make(map[string]uint32)
	for _, n := range nodes {
		if n.Name == "" {
			continue
		}
		if _, ok := nameOffset[n.Name]; ok {
			continue
		}
		nameOffset[n.Name] = uint32(len(stringPool))
		stringPool = append(stringPool, []byte(n.Name)...)
	}

	src := []byte(in.SourceText)

	// 一次性预计算 byteOffset -> utf16Offset 映射表，避免逐节点从头扫描（O(n²)）。
	// u16At[b] = 源码前 b 个字节对应的 UTF-16 code unit 数。
	// 注意：只在合法 UTF-8 起始字节处累加；连续字节不重复计数。
	u16At := make([]uint32, len(src)+1)
	units := uint32(0)
	for i := 0; i <= len(src); i++ {
		u16At[i] = units
		if i < len(src) {
			c := src[i]
			if c&0xC0 != 0x80 { // 非续字节 = 一个字符的起始
				if c&0xF8 == 0xF0 {
					units += 2 // 4 字节 UTF-8 = surrogate pair
				} else {
					units++
				}
			}
		}
	}
	utf16Lookup := func(byteOffset int) uint32 {
		if byteOffset < 0 { byteOffset = 0 }
		if byteOffset > len(src) { byteOffset = len(src) }
		return u16At[byteOffset]
	}

	// 计算偏移
	nodeTableOffset := uint64(HeaderSize)
	nodeTableBytes := uint64(len(nodes)) * uint64(NodeRecordSize)
	stringTableOffset := nodeTableOffset + nodeTableBytes
	sourceTextOffset := stringTableOffset + uint64(len(stringPool))
	totalSize := sourceTextOffset + uint64(len(src))

	buf := make([]byte, totalSize)

	// 先编码节点表，用于计算父子/兄弟 index。
	// 值切片替代 []*NodeRecord：一次连续分配，消除每节点一次 &NodeRecord{} 堆分配与指针追逐。
	records := make([]NodeRecord, len(nodes))
	for i, n := range nodes {
		startU16, endU16 := n.StartUTF16, n.EndUTF16
		if !n.ExplicitUTF16 {
			startU16 = utf16Lookup(int(n.StartByte))
			endU16 = utf16Lookup(int(n.EndByte))
		}
		rec := &records[i]
		rec.NodeID = n.NodeID
		rec.TypeID = n.TypeID
		rec.Flags = n.Flags
		rec.ParentIndex = InvalidIndex
		rec.FirstChildIndex = InvalidIndex
		rec.NextSiblingIndex = InvalidIndex
		rec.StartUTF16 = startU16
		rec.EndUTF16 = endU16
		rec.StartByte = n.StartByte
		rec.EndByte = n.EndByte
		if n.Name != "" {
			rec.NameOffset = nameOffset[n.Name]
			rec.NameLength = uint32(len(n.Name))
		}
	}

	// 建立 parent/firstChild/nextSibling 索引关系。
	// lastChild 原为 map[parentIndex]uint64：parentIndex 是 [0,len(nodes)) 的紧凑下标，
	// 既不需要 hash 也不需要 evacuate——直接按 parentIndex 索引数组即可 O(1)。
	// 槽内存 idx+1，0 表示"该父尚无子节点"，避免与合法 index 0 冲突。
	lastChild := make([]uint64, len(nodes))
	rootIndex := uint64(0)
	for i, n := range nodes {
		idx := uint64(i)
		if i == 0 {
			rootIndex = idx
		}
		if n.ParentID == 0 {
			continue
		}
		pIdx, ok := idToIndex.get(n.ParentID)
		if !ok {
			return nil, fmt.Errorf("node %d has unknown parent %d", n.NodeID, n.ParentID)
		}
		records[i].ParentIndex = pIdx
		if slot := lastChild[pIdx]; slot != 0 {
			records[slot-1].NextSiblingIndex = idx
		} else {
			records[pIdx].FirstChildIndex = idx
		}
		lastChild[pIdx] = idx + 1
	}

	langID := in.LanguageID
	if langID == 0 {
		langID = LanguageIDToy
	}
	parserVer := in.ParserVersion
	if parserVer == 0 {
		parserVer = 1
	}

	h := &SnapshotHeader{
		Magic:            Magic,
		ProtocolVersion:  ProtocolVersion,
		HeaderSize:       HeaderSize,
		SessionID:        in.SessionID,
		DocumentID:       in.DocumentID,
		TreeID:           in.TreeID,
		SnapshotID:       in.SnapshotID,
		DocumentVersion:  in.DocumentVersion,
		RootNodeIndex:    rootIndex,
		NodeTableOffset:  nodeTableOffset,
		NodeTableCount:   uint64(len(nodes)),
		StringTableOffset: stringTableOffset,
		StringTableSize:  uint64(len(stringPool)),
		SourceTextOffset: sourceTextOffset,
		SourceTextSize:   uint64(len(src)),
		TotalSize:        totalSize,
		LanguageID:       langID,
		ParserVersion:    parserVer,
		Reserved:         0,
	}
	copy(buf[0:HeaderSize], EncodeHeader(h))

	for i := range records {
		off := nodeTableOffset + uint64(i)*uint64(NodeRecordSize)
		// 直接编码进最终 buf 的节点表区段，省去每节点一次 64B 中间切片与 copy。
		encodeNodeTo(buf[off:off+uint64(NodeRecordSize)], &records[i])
	}
	copy(buf[stringTableOffset:], stringPool)
	copy(buf[sourceTextOffset:], src)

	return buf, nil
}

// utf16Offset 把 UTF-8 字节偏移转换为 UTF-16 code unit 偏移。
func utf16Offset(src []byte, byteOffset int) uint32 {
	if byteOffset > len(src) {
		byteOffset = len(src)
	}
	units := 0
	for i := 0; i < byteOffset; {
		r, size := decodeRune(src[i:])
		if r > 0xFFFF {
			units += 2 // surrogate pair
		} else {
			units++
		}
		i += size
	}
	return uint32(units)
}

// decodeRune 是 utf8.DecodeRune 的轻量内联版，避免额外 import 依赖。
func decodeRune(b []byte) (rune, int) {
	if len(b) == 0 {
		return 0, 0
	}
	c := b[0]
	switch {
	case c < 0x80:
		return rune(c), 1
	case c&0xE0 == 0xC0 && len(b) >= 2:
		return rune(c&0x1F)<<6 | rune(b[1]&0x3F), 2
	case c&0xF0 == 0xE0 && len(b) >= 3:
		return rune(c&0x0F)<<12 | rune(b[1]&0x3F)<<6 | rune(b[2]&0x3F), 3
	case c&0xF8 == 0xF0 && len(b) >= 4:
		return rune(c&0x07)<<18 | rune(b[1]&0x3F)<<12 | rune(b[2]&0x3F)<<6 | rune(b[3]&0x3F), 4
	default:
		return rune(c), 1
	}
}

// utf16Len 返回一段 UTF-8 文本的 UTF-16 code unit 长度（用于测试断言）。
func utf16Len(s string) int {
	return len(utf16.Encode([]rune(s)))
}

// PublishAtomic 以原子方式发布快照：先写 .tmp，fsync，关闭，再 rename 到最终路径。
// Kotlin 侧只会映射最终路径，因此绝不会读到半成品。
func PublishAtomic(dir string, snapshotID uint64, data []byte) (string, error) {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	final := filepath.Join(dir, fmt.Sprintf("snapshot-%d.bin", snapshotID))
	tmp := filepath.Join(dir, fmt.Sprintf("snapshot-%d.tmp", snapshotID))
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o644)
	if err != nil {
		return "", err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		return "", err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return "", err
	}
	if err := f.Close(); err != nil {
		return "", err
	}
	if err := os.Rename(tmp, final); err != nil {
		return "", err
	}
	// 目录 fsync，确保 rename 持久化（对崩溃恢复有意义）
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		d.Close()
	}
	return final, nil
}

// SanityCheck 在写入前做自校验，尽早发现布局错误。
func SanityCheck(data []byte) error {
	if len(data) < int(HeaderSize) {
		return fmt.Errorf("data shorter than header")
	}
	h, err := DecodeHeader(data)
	if err != nil {
		return err
	}
	if h.Magic != Magic {
		return fmt.Errorf("bad magic: %x", h.Magic)
	}
	if h.HeaderSize != HeaderSize {
		return fmt.Errorf("bad header size: %d", h.HeaderSize)
	}
	if h.TotalSize != uint64(len(data)) {
		return fmt.Errorf("total size mismatch: header=%d actual=%d", h.TotalSize, len(data))
	}
	expected := h.NodeTableOffset + h.NodeTableCount*uint64(NodeRecordSize)
	if expected != h.StringTableOffset {
		return fmt.Errorf("node/string table overlap: expected string offset %d, got %d", expected, h.StringTableOffset)
	}
	return nil
}
